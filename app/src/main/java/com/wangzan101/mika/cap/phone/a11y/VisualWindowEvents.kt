package com.wangzan101.mika.cap.phone.a11y

/** Bounded, in-memory window metadata only. Callers supply IDs independently proven masked/cropped. */
internal class VisualWindowEvents(private val capacity: Int = 128) {
    enum class Kind { TITLE_ONLY, OWN_STATE, STRUCTURAL, STATE, TOPOLOGY, FOCUS, GEOMETRY }
    enum class Check { CLEAN, MASKED_CHROME, UNPROVEN_EVENT, HISTORY_LOST,
        TARGET_EVENT, ISLAND_EVENT, BAR_EVENT, OTHER_STATE, OTHER_TOPOLOGY, OTHER_FOCUS, OTHER_GEOMETRY }
    enum class Type { UNKNOWN, APP, IME, SYSTEM, ACCESSIBILITY_OVERLAY, OTHER }
    data class Box(val left:Int, val top:Int, val right:Int, val bottom:Int) {
        fun disjoint(other:Box) = left < right && top < bottom &&
            (right <= other.left || left >= other.right || bottom <= other.top || top >= other.bottom)
    }
    /** Issued only by ControlBorderWindow for a passive, non-touchable attached View.
     * Never interchangeable with the (touchable, cropped) island. */
    data class Border(val id: Int, val attachment: Long)
    data class Geometry(val type:Type, val island:Boolean, val passive:Boolean, val box:Box,
                        val border: Border? = null)
    data class Diagnostic(val check:Check, val type:Type, val island:Boolean, val bar:Boolean,
                          val changes:Int, val target:Boolean)
    private data class Change(val sequence:Long, val window:Int, val kind:Kind,
                              val geometry:Geometry?, val flags:Int)
    companion object { const val ISLAND_TITLE = "MikaTaskIsland" }
    private val changes = arrayOfNulls<Change>(capacity)

    fun record(sequence: Long, window: Int, kind: Kind, geometry:Geometry?=null, flags:Int=0) {
        changes[(sequence % capacity).toInt()] = Change(sequence, window, kind, geometry, flags)
    }

    fun check(from: Long, to: Long, own: Set<Int>, bars: Set<Int>, target: Int? = null, crop:Box?=null, eligibleFlags:Int=0,
              onBlocked:((Diagnostic)->Unit)?=null, border:Border?=null): Check {
        if (from == to) return Check.CLEAN
        if (from < 0 || to < from || to - from > capacity) return Check.HISTORY_LOST
        for (sequence in (from + 1)..to) {
            val change = changes[(sequence % capacity).toInt()]
                ?.takeIf { it.sequence == sequence } ?: return Check.HISTORY_LOST
            val meta = change.geometry
            // API 34+ captures *the target window*, not this overlay. An immutable
            // attachment token must match both at event time and at fresh inspection.
            val paintOnly = border != null && target != null && target != change.window &&
                border.id == change.window && meta?.border == border && meta.passive &&
                meta.type == Type.ACCESSIBILITY_OVERLAY && !meta.island
            if (change.window < 0 || change.window == target || when (change.kind) {
                Kind.TITLE_ONLY -> !paintOnly && change.window !in own && change.window !in bars
                Kind.OWN_STATE -> !paintOnly && change.window !in own
                Kind.GEOMETRY -> {
                    val data=change.geometry
                    val masked=data!=null && crop!=null && data.passive && data.box.disjoint(crop) &&
                        (data.type==Type.ACCESSIBILITY_OVERLAY && data.island && change.window in own ||
                         data.type==Type.SYSTEM && change.window in bars)
                    change.flags==0 || change.flags and eligibleFlags.inv()!=0 || !(paintOnly || masked)
                }
                else -> true
            }) {
                val verdict=when {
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
                onBlocked?.invoke(Diagnostic(verdict,change.geometry?.type ?: Type.UNKNOWN,
                    change.geometry?.island==true,change.window in bars,change.flags,change.window==target))
                return verdict
            }
        }
        return Check.MASKED_CHROME
    }
}
