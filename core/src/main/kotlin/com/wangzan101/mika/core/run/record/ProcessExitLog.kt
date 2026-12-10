package com.wangzan101.mika.core.run.record

import java.io.File

/**
 * 进程历史退出记录（供 Android 11+ ActivityManager.getHistoricalProcessExitReasons 采集落盘）。
 * 纯数据结构与去重落盘逻辑放在 core，便于 JVM 单元测试覆盖。
 */
data class ProcessExitRecord(
    val pid: Int,
    val processName: String,
    val reasonCode: Int,
    val reasonName: String,
    val status: Int,
    val importance: Int,
    val pssKb: Long,
    val rssKb: Long,
    val timestampMs: Long,
    val description: String,
) {
    fun uniqueKey(): String = "$pid:$timestampMs"

    fun toJsonLine(): String = buildString {
        append('{')
        append("\"pid\":").append(pid)
        append(",\"process\":").append(json(processName))
        append(",\"reason_code\":").append(reasonCode)
        append(",\"reason\":").append(json(reasonName))
        append(",\"status\":").append(status)
        append(",\"importance\":").append(importance)
        append(",\"pss_kb\":").append(pssKb)
        append(",\"rss_kb\":").append(rssKb)
        append(",\"timestamp_ms\":").append(timestampMs)
        append(",\"description\":").append(json(description))
        append('}')
    }

    private companion object {
        fun json(s: String): String = buildString {
            append('"')
            for (c in s) when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
            append('"')
        }
    }
}

object ProcessExitLog {
    private const val MAX_SEEN_KEYS = 128

    /** 映射 Android ApplicationExitInfo.REASON_* 常量码为可读名称（不依赖 Android SDK）。 */
    fun reasonName(code: Int): String = when (code) {
        0 -> "UNKNOWN"
        1 -> "EXIT_SELF"
        2 -> "SIGNALED"
        3 -> "LOW_MEMORY"
        4 -> "CRASH"
        5 -> "CRASH_NATIVE"
        6 -> "ANR"
        7 -> "INITIALIZATION_FAILURE"
        8 -> "PERMISSION_CHANGE"
        9 -> "EXCESSIVE_RESOURCE_USAGE"
        10 -> "USER_REQUESTED"
        11 -> "USER_STOPPED"
        12 -> "DEPENDENCY_DIED"
        13 -> "OTHER"
        14 -> "FREEZER"
        15 -> "PACKAGE_STATE_CHANGE"
        16 -> "PACKAGE_UPDATED"
        else -> "CODE_$code"
    }

    /**
     * 将尚未记录过的退出条目按时间正序追加写入 [logFile]（NDJSON），并更新去重游标 [seenFile]。
     * 返回本次新增写入的记录列表。
     */
    fun appendNew(
        logFile: File,
        seenFile: File,
        records: List<ProcessExitRecord>,
    ): List<ProcessExitRecord> {
        if (records.isEmpty()) return emptyList()
        logFile.parentFile?.mkdirs()
        seenFile.parentFile?.mkdirs()
        val seen = LinkedHashSet<String>()
        if (seenFile.isFile) {
            runCatching {
                seenFile.readLines().map(String::trim).filter(String::isNotEmpty).forEach(seen::add)
            }
        }
        val newlyAdded = records
            .sortedBy { it.timestampMs }
            .filter { seen.add(it.uniqueKey()) }
        if (newlyAdded.isEmpty()) return emptyList()
        val payload = buildString {
            newlyAdded.forEach { append(it.toJsonLine()).append('\n') }
        }
        logFile.appendText(payload)
        val trimmedSeen = if (seen.size > MAX_SEEN_KEYS) seen.toList().takeLast(MAX_SEEN_KEYS) else seen.toList()
        seenFile.writeText(trimmedSeen.joinToString("\n") + "\n")
        return newlyAdded
    }
}
