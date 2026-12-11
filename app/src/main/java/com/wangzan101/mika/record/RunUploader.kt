package com.wangzan101.mika.record

import android.content.Context
import android.util.Log
import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.core.cloud.CloudHttpError
import com.wangzan101.mika.core.run.record.Redactor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * 运行记录上传队列：files/run-upload/pending/<运行编号>.json 是待上传副本，uploaded/<运行编号> 是已上传标记。
 * 副本在运行目录被 30 次保留上限清理之前生成，所以上传成功前记录不会丢。
 * 截图不上传：截图是图片，现有文字脱敏处理不了。文本在落盘时已由 Redactor 脱敏，入队时再过一遍。
 */
class RunUploader private constructor(private val filesDir: File) {
    private val runs = File(filesDir, "runs")
    private val pending = File(filesDir, "run-upload/pending").apply { mkdirs() }
    private val uploaded = File(filesDir, "run-upload/uploaded").apply { mkdirs() }
    private val rejected = File(filesDir, "run-upload/rejected").apply { mkdirs() }
    private val idPattern = Regex("""\d{8}-\d{6}-[a-z0-9]{6}""")
    private val json = Json { ignoreUnknownKeys = true }
    @Volatile private var nextAttemptAt = 0L
    private var backoffMs = 30_000L

    /** 把手机上还保留、尚未入队或上传的运行记录复制进队列；已经被清理掉的旧记录无法补回。 */
    @Synchronized
    fun enqueueRetained() {
        val metrics = readMetrics()
        runs.listFiles { f -> f.isDirectory && idPattern.matches(f.name) }.orEmpty().forEach { dir ->
            val id = dir.name
            if (File(pending, "$id.json").exists() || File(uploaded, id).exists() || File(rejected, id).exists()) return@forEach
            val runFile = File(dir, "run.json")
            if (!runFile.isFile) return@forEach
            val run = runCatching { json.parseToJsonElement(runFile.readText()) as JsonObject }.getOrNull() ?: return@forEach
            // 还没结束的运行等结束后再传。
            if (run["endedAtMs"] == null || run["endedAtMs"].toString() == "null") return@forEach
            val events = File(dir, "events.jsonl").takeIf { it.isFile }?.readText().orEmpty()
            val safeRun = redactJson(run) ?: return@forEach
            val metric = metrics[id]
            val safeMetrics = metric?.let { redactJson(it) }
            if (metric != null && safeMetrics == null) return@forEach
            val payload = buildJsonObject {
                put("run_id", id)
                put("run", safeRun)
                put("events", Redactor.text(events))
                safeMetrics?.let { put("metrics", it) }
            }
            runCatching {
                val tmp = File(pending, "$id.json.tmp")
                tmp.writeText(payload.toString())
                tmp.renameTo(File(pending, "$id.json"))
            }.onFailure { Log.w(TAG, "enqueue failed") }
        }
    }

    private fun readMetrics(): Map<String, JsonObject> {
        val file = File(filesDir, "run-metrics.jsonl")
        if (!file.isFile) return emptyMap()
        return file.readLines().mapNotNull { line ->
            val obj = runCatching { json.parseToJsonElement(line) as JsonObject }.getOrNull() ?: return@mapNotNull null
            val id = obj["runId"]?.toString()?.trim('"') ?: return@mapNotNull null
            id to obj
        }.toMap()
    }

    /** 脱敏后再解析；解析失败返回 null，这一条不入队、不上传，绝不退回未再脱敏的原文。 */
    private fun redactJson(obj: JsonObject): JsonObject? =
        runCatching { json.parseToJsonElement(Redactor.text(obj.toString())) as JsonObject }.getOrNull()

    /** 逐条上传；失败按指数退避，成功前副本留在 pending。 */
    suspend fun flush(api: CloudApi, ready: () -> Boolean) {
        enqueueRetained()
        if (!ready() || System.currentTimeMillis() < nextAttemptAt) return
        val files = pending.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty().sortedBy { it.name }
        for (file in files) {
            val payload = runCatching { json.parseToJsonElement(file.readText()) as JsonObject }.getOrNull()
            if (payload == null) {
                file.renameTo(File(rejected, file.name.removeSuffix(".json")))
                continue
            }
            val id = file.name.removeSuffix(".json")
            try {
                val run = payload["run"] as? JsonObject ?: buildJsonObject { }
                val events = payload["events"]?.toString()?.let { unquote(it) }.orEmpty()
                api.uploadRun(id, run, events, payload["metrics"] as? JsonObject)
                File(uploaded, id).writeText("")
                file.delete()
                backoffMs = 30_000L
            } catch (e: CloudHttpError) {
                if (e.status in 400..499 && e.status != 401 && e.status != 408 && e.status != 429) {
                    file.renameTo(File(rejected, id))
                    continue
                }
                defer()
                return
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                defer()
                return
            }
        }
    }

    private fun unquote(raw: String): String =
        runCatching { json.decodeFromString(kotlinx.serialization.serializer<String>(), raw) }.getOrDefault(raw)

    private fun defer() {
        nextAttemptAt = System.currentTimeMillis() + backoffMs
        backoffMs = (backoffMs * 2).coerceAtMost(30 * 60_000L)
    }

    companion object {
        private const val TAG = "RunUploader"
        @Volatile private var instance: RunUploader? = null
        fun shared(context: Context): RunUploader = instance ?: synchronized(this) {
            instance ?: RunUploader(context.applicationContext.filesDir).also { instance = it }
        }

        /** 运行记录清理时调用：只有已经复制进队列或已上传的记录才允许删除。 */
        fun safeToPrune(filesDir: File, runId: String): Boolean {
            val base = File(filesDir, "run-upload")
            // 上传队列还没建立时，一律不删，避免旧记录在复制进队列之前被清掉。
            if (!File(base, "pending").exists()) return false
            // 被云端拒绝的记录没有上传成功，原记录也不删。
            return File(base, "pending/$runId.json").exists() || File(base, "uploaded/$runId").exists()
        }
    }
}
