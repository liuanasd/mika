package com.wangzan101.mika.record

import android.content.Context
import android.util.Log
import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.core.cloud.CloudHttpError
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * 旧运行记录的最小诊断摘要队列。原始事件只留给本机历史，不把摘要当作可还原的运行记录。
 * 入队及重发都从零构建允许的字段。云端绑定任务的反馈、学习授权与手机本地历史互相独立。
 */
class RunUploader private constructor(private val filesDir: File) {
    private val runs = File(filesDir, "runs")
    private val pending = File(filesDir, "run-upload/pending").apply { mkdirs() }
    private val uploaded = File(filesDir, "run-upload/uploaded").apply { mkdirs() }
    private val rejected = File(filesDir, "run-upload/rejected").apply { mkdirs() }
    private val json = Json { ignoreUnknownKeys = true }
    @Volatile private var nextAttemptAt = 0L
    private var backoffMs = 30_000L

    /** 只给已结束的运行生成诊断摘要；不将本地正文复制到上传队列。 */
    @Synchronized
    fun enqueueRetained() {
        val metrics by lazy(LazyThreadSafetyMode.NONE) { runCatching { readMetrics() }.getOrDefault(emptyMap()) }
        runs.listFiles { f -> f.isDirectory && LegacyRunMetadata.idPattern.matches(f.name) }.orEmpty().forEach { dir ->
            val id = dir.name
            if (File(pending, "$id.json").exists() || File(uploaded, id).exists() || File(rejected, id).exists()) return@forEach
            val runFile = File(dir, "run.json")
            if (!runFile.isFile || runFile.length() > MAX_FILE_BYTES) return@forEach
            runCatching {
                val run = json.parseToJsonElement(runFile.readText()) as JsonObject
                val events = File(dir, "events.jsonl")
                val metadata = if (events.isFile) {
                    events.useLines { lines -> LegacyRunMetadata.project(id, run, lines, metrics[id]) }
                } else {
                    LegacyRunMetadata.project(id, run, emptySequence(), metrics[id])
                } ?: return@runCatching
                val tmp = File(pending, "$id.json.tmp")
                tmp.writeText(metadata.pendingJson())
                tmp.renameTo(File(pending, "$id.json"))
            }.onFailure { Log.w(TAG, "enqueue failed") }
        }
    }

    private fun readMetrics(): Map<String, JsonObject> {
        val file = File(filesDir, "run-metrics.jsonl")
        if (!file.isFile) return emptyMap()
        return file.useLines { lines ->
            lines.mapNotNull { line ->
                val obj = runCatching { json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: return@mapNotNull null
                LegacyRunMetadata.metricsEntry(obj)
            }.toMap()
        }
    }

    /** 逐条上传；失败按指数退避，成功前副本留在 pending。 */
    suspend fun flush(api: CloudApi, ready: () -> Boolean) {
        enqueueRetained()
        if (!ready() || System.currentTimeMillis() < nextAttemptAt) return
        val files = pending.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty().sortedBy { it.name }
        for (file in files) {
            val id = file.name.removeSuffix(".json")
            if (!LegacyRunMetadata.idPattern.matches(id)) continue
            val metadata = runCatching {
                if (file.length() > MAX_FILE_BYTES) return@runCatching null
                val payload = json.parseToJsonElement(file.readText()) as JsonObject
                LegacyRunMetadata.fromPending(id, payload)
            }.getOrNull()
            if (metadata == null) {
                quarantine(file, id)
                continue
            }
            try {
                if (!ready()) return
                api.uploadRun(id, metadata.run, metadata.events, metadata.metrics)
                File(uploaded, id).writeText("")
                file.delete()
                backoffMs = 30_000L
            } catch (e: CloudHttpError) {
                if (e.status in 400..499 && e.status != 401 && e.status != 408 && e.status != 429) {
                    quarantine(file, id)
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

    private fun quarantine(file: File, id: String) {
        // Never transmit raw legacy bytes on failure, or overwrite another retained copy.
        val target = File(rejected, id)
        if (!target.exists()) file.renameTo(target)
    }

    private fun defer() {
        nextAttemptAt = System.currentTimeMillis() + backoffMs
        backoffMs = (backoffMs * 2).coerceAtMost(30 * 60_000L)
    }

    companion object {
        private const val TAG = "RunUploader"
        private const val MAX_FILE_BYTES = 4L * 1024 * 1024 // Local legacy files only. The wire projection is much smaller.
        @Volatile private var instance: RunUploader? = null
        fun shared(context: Context): RunUploader = instance ?: synchronized(this) {
            instance ?: RunUploader(context.applicationContext.filesDir).also { instance = it }
        }

        /** 本机历史保留上限只对已入队或已上传诊断摘要的记录生效；摘要不包含正文。 */
        fun safeToPrune(filesDir: File, runId: String): Boolean {
            val base = File(filesDir, "run-upload")
            // 上传队列还没建立时，一律不删，避免旧记录在复制进队列之前被清掉。
            if (!File(base, "pending").exists()) return false
            // 被云端拒绝的记录没有上传成功，原记录也不删。
            return File(base, "pending/$runId.json").exists() || File(base, "uploaded/$runId").exists()
        }
    }
}
