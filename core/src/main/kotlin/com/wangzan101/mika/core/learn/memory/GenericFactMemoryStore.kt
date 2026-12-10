package com.wangzan101.mika.core.learn.memory

import com.wangzan101.mika.core.workspace.AtomicFiles
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * L3 跨 App 通用长期记忆（KV 偏好/事实存储）：
 * - 默认空初始化，零业务硬编码；
 * - 支持读写、删除与基于关键词/标签的检索召回，持久化落盘供跨任务复用。
 */
@Serializable
data class GenericFactEntry(
    val key: String,
    val value: String,
    val tags: List<String> = emptyList(),
    val updatedAtMs: Long = 0L,
)

@Serializable
private data class GenericFactSnapshot(
    val version: Int = 1,
    val facts: List<GenericFactEntry> = emptyList(),
)

class GenericFactMemoryStore(
    private val file: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val facts = LinkedHashMap<String, GenericFactEntry>()

    init {
        loadFromDisk()
    }

    @Synchronized
    fun put(
        key: String,
        value: String,
        tags: List<String> = emptyList(),
        nowMs: Long = clock(),
    ): GenericFactEntry {
        val cleanKey = key.trim().take(120)
        val cleanVal = value.trim().take(500)
        require(cleanKey.isNotEmpty()) { "key must not be blank" }
        require(cleanVal.isNotEmpty()) { "value must not be blank" }
        val cleanTags = tags.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct().take(10)
        val entry = GenericFactEntry(cleanKey, cleanVal, cleanTags, nowMs)
        facts[cleanKey] = entry
        trimToCapacity()
        saveToDisk()
        return entry
    }

    @Synchronized
    fun get(key: String): GenericFactEntry? = facts[key.trim()]

    @Synchronized
    fun delete(key: String): Boolean {
        val removed = facts.remove(key.trim()) != null
        if (removed) saveToDisk()
        return removed
    }

    @Synchronized
    fun all(): List<GenericFactEntry> = facts.values.sortedByDescending { it.updatedAtMs }

    @Synchronized
    fun count(): Int = facts.size

    @Synchronized
    fun search(query: String, limit: Int = 5): List<GenericFactEntry> {
        val q = query.trim().lowercase()
        if (q.isEmpty() || facts.isEmpty()) return emptyList()
        val tokens = q.split(TOKEN_SPLIT).filter { it.length >= 2 }.distinct()
        return facts.values
            .map { entry -> entry to score(entry, q, tokens) }
            .filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<GenericFactEntry, Int>> { it.second }.thenByDescending { it.first.updatedAtMs })
            .take(limit.coerceIn(1, 20))
            .map { it.first }
    }

    @Synchronized
    fun renderRelevant(query: String, maxChars: Int = DEFAULT_MAX_INJECT_CHARS): String? {
        if (facts.isEmpty() || maxChars <= 0) return null
        val matched = search(query, limit = 5)
        if (matched.isEmpty()) return null
        val text = buildString {
            append("[L3 User Facts]\n")
            matched.forEach { e -> append("- ").append(e.key).append(": ").append(e.value).append('\n') }
        }.trimEnd()
        return if (text.length <= maxChars) text else text.take((maxChars - 1).coerceAtLeast(1)) + "…"
    }

    @Synchronized
    fun clear() {
        facts.clear()
        runCatching { file.delete() }
    }

    private fun score(entry: GenericFactEntry, fullQuery: String, tokens: List<String>): Int {
        var s = 0
        val k = entry.key.lowercase()
        val v = entry.value.lowercase()
        if (k in fullQuery || fullQuery in k) s += 4
        if (entry.tags.any { it in fullQuery || fullQuery in it }) s += 3
        for (tok in tokens) {
            if (tok in k) s += 2
            if (tok in v) s += 1
            if (entry.tags.any { tok in it }) s += 2
        }
        return s
    }

    private fun trimToCapacity() {
        while (facts.size > MAX_FACTS) {
            val oldest = facts.values.minByOrNull { it.updatedAtMs }?.key ?: break
            facts.remove(oldest)
        }
    }

    private fun loadFromDisk() {
        if (!file.isFile) return
        val snap = runCatching {
            json.decodeFromString<GenericFactSnapshot>(file.readText(Charsets.UTF_8))
        }.getOrNull() ?: return
        facts.clear()
        for (f in snap.facts) {
            if (f.key.isNotBlank() && f.value.isNotBlank()) facts[f.key] = f
        }
    }

    private fun saveToDisk() {
        runCatching {
            file.parentFile?.mkdirs()
            val payload = json.encodeToString(GenericFactSnapshot(facts = facts.values.toList()))
            AtomicFiles.write(file, payload.toByteArray(Charsets.UTF_8), durable = false)
        }
    }

    companion object {
        const val DEFAULT_MAX_INJECT_CHARS = 300
        private const val MAX_FACTS = 200
        private val TOKEN_SPLIT = Regex("[\\s,.;:!?/\\\\|()\\[\\]{}\"']+|[，。；：！？、（）【】]+")
    }
}
