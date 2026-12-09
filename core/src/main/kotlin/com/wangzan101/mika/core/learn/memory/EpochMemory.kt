package com.wangzan101.mika.core.learn.memory

/** Reserve framing space and use UTF-8 byte count as a conservative local limit for byte-based tokenizers. */
object StartupMemoryPrefix {
    const val MAX_TOKENS = 800
    // Separate cacheable system memory and legacy conversation memory with overhead reserved for framing.
    const val SYSTEM_BYTES = 432
    const val HISTORY_BYTES = 320
    private const val FRAMING_RESERVE = 16

    fun bytes(value: String): Int = value.toByteArray(Charsets.UTF_8).size

    /** Preserve UTF-8 character boundaries even for supplementary code points. */
    fun clip(value: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        var i = 0
        var used = 0
        while (i < value.length) {
            val cp = Character.codePointAt(value, i)
            val size = when {
                cp <= 0x7f -> 1
                cp <= 0x7ff -> 2
                cp <= 0xffff -> 3
                else -> 4
            }
            if (used + size > maxBytes) break
            used += size
            i += Character.charCount(cp)
        }
        return value.substring(0, i).trimEnd()
    }

    /** Caller supplies each section in deterministic priority order, most useful entries first. */
    fun freeze(sections: Iterable<String>): String? {
        val out = StringBuilder()
        var bytesLeft = MAX_TOKENS - FRAMING_RESERVE
        for (section in sections) {
            val entry = section.trim()
            if (entry.isEmpty()) continue
            val cost = bytes(entry) + if (out.isEmpty()) 0 else 2
            if (cost > bytesLeft) continue
            if (out.isNotEmpty()) out.append("\n\n")
            out.append(entry)
            bytesLeft -= cost
        }
        return out.toString().ifEmpty { null }
    }
}

/** Run-local record: compaction can only replace the mutable suffix, never the startup/cache prefix. */
class EpochMemory<T>(
    val stablePrefix: String?,
    private val stepsPerEpoch: Int = DEFAULT_STEPS_PER_EPOCH,
    private val compress: (priorSummary: String?, completedSteps: List<T>) -> String,
) {
    init {
        require(stepsPerEpoch in 15..20)
    }

    data class View<T>(
        val stablePrefix: String?,
        val epochs: Int,
        val rollingSummary: String?,
        val recentSteps: List<T>,
    )

    private var epochs = 0
    private var summary: String? = null
    private val recent = mutableListOf<T>()

    /**
     * Use with sanitized, completed step evidence only. A failed compressor keeps the entire epoch;
     * the caller may retry [compact] without appending another copy of the step.
     */
    fun record(step: T) {
        check(recent.size < stepsPerEpoch) { "Retry compacting the previous epoch first" }
        recent.add(step)
        compact()
    }

    fun compact() {
        if (recent.size < stepsPerEpoch) return
        val next = compress(summary, recent.toList()).trim()
        check(next.isNotEmpty()) { "Epoch compressor must preserve evidence in a non-empty summary" }
        check(next.toByteArray(Charsets.UTF_8).size <= MAX_SUMMARY_BYTES) { "Epoch summary exceeds its budget" }
        summary = next
        recent.clear()
        epochs++
    }

    fun view(): View<T> = View(stablePrefix, epochs, summary, recent.toList())

    companion object {
        const val DEFAULT_STEPS_PER_EPOCH = 18
        const val MAX_SUMMARY_BYTES = 4096
    }
}

/** UNKNOWN and CONFIRMED are terminal and may never acquire a dispatch permit. */
enum class ActionLedgerState {
    PREPARED, IN_FLIGHT, CONFIRMED, UNKNOWN;

    fun mayAdvanceTo(next: ActionLedgerState): Boolean = when (this) {
        PREPARED -> next == IN_FLIGHT
        IN_FLIGHT -> next == CONFIRMED || next == UNKNOWN
        CONFIRMED, UNKNOWN -> false
    }
}
