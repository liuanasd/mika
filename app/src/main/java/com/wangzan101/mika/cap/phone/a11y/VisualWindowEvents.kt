package com.wangzan101.mika.cap.phone.a11y

/** Bounded, in-memory window metadata only. Callers supply IDs independently proven masked/cropped. */
internal class VisualWindowEvents(private val capacity: Int = 128) {
    enum class Kind { TITLE_ONLY, OWN_STATE, STRUCTURAL, STATE, TOPOLOGY, FOCUS, GEOMETRY }
    enum class Check { CLEAN, MASKED_CHROME, UNPROVEN_EVENT, HISTORY_LOST,
        TARGET_EVENT, ISLAND_EVENT, BAR_EVENT, OTHER_STATE, OTHER_TOPOLOGY, OTHER_FOCUS, OTHER_GEOMETRY }
    private data class Change(val sequence: Long, val window: Int, val kind: Kind)
    private val changes = arrayOfNulls<Change>(capacity)

    fun record(sequence: Long, window: Int, kind: Kind) {
        changes[(sequence % capacity).toInt()] = Change(sequence, window, kind)
    }

    fun check(from: Long, to: Long, own: Set<Int>, bars: Set<Int>, target: Int? = null): Check {
        if (from == to) return Check.CLEAN
        if (from < 0 || to < from || to - from > capacity) return Check.HISTORY_LOST
        for (sequence in (from + 1)..to) {
            val change = changes[(sequence % capacity).toInt()]
                ?.takeIf { it.sequence == sequence } ?: return Check.HISTORY_LOST
            if (change.window < 0 || when (change.kind) {
                Kind.TITLE_ONLY -> change.window !in own && change.window !in bars
                Kind.OWN_STATE -> change.window !in own
                else -> true
            }) return when {
                target==null -> Check.UNPROVEN_EVENT
                change.window==target -> Check.TARGET_EVENT
                change.window in own -> Check.ISLAND_EVENT
                change.window in bars -> Check.BAR_EVENT
                change.kind==Kind.STATE -> Check.OTHER_STATE
                change.kind==Kind.TOPOLOGY -> Check.OTHER_TOPOLOGY
                change.kind==Kind.FOCUS -> Check.OTHER_FOCUS
                change.kind==Kind.GEOMETRY -> Check.OTHER_GEOMETRY
                else -> Check.UNPROVEN_EVENT
            }
        }
        return Check.MASKED_CHROME
    }
}
