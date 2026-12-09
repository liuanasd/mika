package com.wangzan101.mika.core.safety.guard

/** Per-run fuse. Only three proved, contiguous no-change phone actions trip it. */
internal class PhoneUiFuse {
    private var streak = 0
    private var lastAfter: Long? = null
    val tripped: Boolean get() = streak >= LIMIT

    /** Reads are ignored by the caller. Unknown action evidence breaks a streak. */
    fun action(signatures: Pair<Long, Long>?): Boolean {
        if (tripped) return false
        if (signatures == null || signatures.first != signatures.second) {
            reset()
            return false
        }
        if (lastAfter != signatures.first) streak = 0
        lastAfter = signatures.second
        return ++streak == LIMIT
    }

    fun reset() { streak = 0; lastAfter = null }

    companion object {
        const val LIMIT = 3
        const val CODE = "phone_ui_unchanged"
        const val REASON = "连续 3 次手机操作前后界面没有变化，已暂停。请检查页面后再继续。"
    }
}
