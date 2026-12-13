package com.wangzan101.mika.cap.phone.shell

/** The island has no generic, shell-command or main-display BACK fallback. */
internal object IslandBackPolicy {
    data class Binding(val display: Int, val task: Int, val pkg: String, val uid: Int)

    fun deliver(expected: Binding, read: () -> Binding?, targetedPair: (Int) -> Boolean): Boolean {
        if (expected.display <= 0 || expected.task <= 0 || expected.pkg.length !in 3..255 ||
            expected.uid <= 0) return false
        return try {
            if (read() != expected) false else targetedPair(expected.uid)
        } catch (_: Exception) {
            false // Unknown delivery is a handoff, never permission to repeat the key.
        }
    }
}
