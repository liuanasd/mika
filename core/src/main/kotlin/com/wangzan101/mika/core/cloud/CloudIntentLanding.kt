package com.wangzan101.mika.core.cloud

/** A local, structural view of a foreground window; contains no user text. */
data class CloudIntentWindow(val packageName: String, val id: Int, val structure: Int)

/** Confirm the resolved Activity, or require a stable, different window and structure. */
class CloudIntentLanding(private val target: String, private val before: CloudIntentWindow?) {
    private var previous: CloudIntentWindow? = null

    fun confirmed(current: CloudIntentWindow?, matchedActivityWindow: Int?): Boolean {
        val settled = current != null && previous == current
        previous = current
        if (current == null || current.packageName != target) return false
        if (current.id >= 0 && current.id == matchedActivityWindow) return true
        return settled && before != null && current.id != before.id && current.structure != before.structure
    }
}
