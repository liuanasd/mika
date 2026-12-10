package com.wangzan101.mika.core.learn.memory

import com.wangzan101.mika.core.workspace.AtomicFiles
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * L2 App/界面经验记忆存储：
 * - 按 `packageName` 持久化轻量经验（常见弹窗关闭方式、易错控件规避提示、关联的蒸馏导航轨迹 ID）；
 * - 严禁硬编码任何特定业务 App，全部由运行时观察沉淀；
 * - 进入对应 App 时按严格字数上限（默认 400 字符）按需注入。
 */
@Serializable
data class AppExperienceEntry(
    val packageName: String,
    val popupDismissHints: List<String> = emptyList(),
    val avoidElementHints: List<String> = emptyList(),
    val linkedTrajectoryIds: List<String> = emptyList(),
    val visitCount: Int = 1,
    val updatedAtMs: Long = 0L,
)

@Serializable
private data class AppExperienceSnapshot(
    val version: Int = 1,
    val entries: List<AppExperienceEntry> = emptyList(),
)

class AppExperienceStore(
    private val file: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val entries = LinkedHashMap<String, AppExperienceEntry>()

    init {
        loadFromDisk()
    }

    @Synchronized
    fun recordAppVisit(
        packageName: String,
        popupDismissHint: String? = null,
        avoidElementHint: String? = null,
        trajectoryId: String? = null,
        nowMs: Long = clock(),
    ): AppExperienceEntry? {
        val pkg = packageName.trim()
        if (pkg.isEmpty() || !PKG_REGEX.matches(pkg)) return null
        val prev = entries[pkg]
        val popups = mergeBounded(prev?.popupDismissHints.orEmpty(), popupDismissHint, MAX_HINTS_PER_FIELD)
        val avoids = mergeBounded(prev?.avoidElementHints.orEmpty(), avoidElementHint, MAX_HINTS_PER_FIELD)
        val trajs = mergeBounded(prev?.linkedTrajectoryIds.orEmpty(), trajectoryId, MAX_HINTS_PER_FIELD)
        val updated = AppExperienceEntry(
            packageName = pkg,
            popupDismissHints = popups,
            avoidElementHints = avoids,
            linkedTrajectoryIds = trajs,
            visitCount = (prev?.visitCount ?: 0) + 1,
            updatedAtMs = nowMs,
        )
        entries[pkg] = updated
        trimToCapacity()
        saveToDisk()
        return updated
    }

    @Synchronized
    fun get(packageName: String): AppExperienceEntry? = entries[packageName.trim()]

    @Synchronized
    fun packages(): List<String> = entries.keys.toList()

    @Synchronized
    fun count(): Int = entries.size

    /** 按严格字数上限渲染单个 App 的 L2 经验注入文本；无记录返回 null。 */
    @Synchronized
    fun renderForInjection(packageName: String, maxChars: Int = DEFAULT_MAX_INJECT_CHARS): String? {
        val entry = entries[packageName.trim()] ?: return null
        if (maxChars <= 0) return null
        val parts = buildList {
            add("[L2 App Experience: ${entry.packageName}, visits=${entry.visitCount}]")
            if (entry.popupDismissHints.isNotEmpty()) {
                add("Popup dismiss: " + entry.popupDismissHints.joinToString("; "))
            }
            if (entry.avoidElementHints.isNotEmpty()) {
                add("Avoid error-prone controls: " + entry.avoidElementHints.joinToString("; "))
            }
            if (entry.linkedTrajectoryIds.isNotEmpty()) {
                add("Linked static trajectories: " + entry.linkedTrajectoryIds.joinToString(", "))
            }
        }
        val rendered = parts.joinToString("\n")
        return if (rendered.length <= maxChars) rendered else rendered.take((maxChars - 1).coerceAtLeast(1)) + "…"
    }

    @Synchronized
    fun clear() {
        entries.clear()
        runCatching { file.delete() }
    }

    private fun mergeBounded(existing: List<String>, incoming: String?, maxItems: Int): List<String> {
        val clean = incoming?.trim()?.take(80)?.ifEmpty { null } ?: return existing
        val next = existing.filterNot { it == clean } + clean
        return next.takeLast(maxItems)
    }

    private fun trimToCapacity() {
        while (entries.size > MAX_APPS) {
            val oldest = entries.values.minByOrNull { it.updatedAtMs }?.packageName ?: break
            entries.remove(oldest)
        }
    }

    private fun loadFromDisk() {
        if (!file.isFile) return
        val snap = runCatching {
            json.decodeFromString<AppExperienceSnapshot>(file.readText(Charsets.UTF_8))
        }.getOrNull() ?: return
        entries.clear()
        for (e in snap.entries) {
            if (PKG_REGEX.matches(e.packageName)) entries[e.packageName] = e
        }
    }

    private fun saveToDisk() {
        runCatching {
            file.parentFile?.mkdirs()
            val payload = json.encodeToString(AppExperienceSnapshot(entries = entries.values.toList()))
            AtomicFiles.write(file, payload.toByteArray(Charsets.UTF_8), durable = false)
        }
    }

    companion object {
        const val DEFAULT_MAX_INJECT_CHARS = 400
        private const val MAX_HINTS_PER_FIELD = 5
        private const val MAX_APPS = 128
        private val PKG_REGEX = Regex("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$")
    }
}
