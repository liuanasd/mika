package com.wangzan101.mika.cap.phone.a11y

import java.util.concurrent.atomic.AtomicInteger

/**
 * Switch-screen / focus-loss self-healing guard for Android 12/13 virtual displays.
 *
 * Before executing an action on a virtual display:
 * 1. Verifies the target [displayId] is alive and the expected [targetPackage] is at the top of the display stack.
 * 2. If focus or top-activity is lost (e.g. after switching apps on the main screen on Android 13 without
 *    OWN_FOCUS), automatically re-launches the target Activity onto [displayId].
 * 3. Tracks consecutive identical frame hashes; if 2 consecutive frames after actions have the exact same
 *    image hash, triggers target Activity recovery and signals a single retry.
 */
class ScreenFocusGuard(
    private val displayAlive: (Int) -> Boolean,
    private val topPackageOnDisplay: (Int) -> String?,
    private val relaunchTarget: suspend (displayId: Int, packageName: String) -> Boolean,
    private val onSelfHealEvent: (kind: String, success: Boolean) -> Unit = { _, _ -> },
) {
    private var lastFrameHash: Long? = null
    private var identicalFrameStreak: Int = 0

    val healAttempts = AtomicInteger(0)
    val healSuccesses = AtomicInteger(0)
    val focusLossCount = AtomicInteger(0)
    val frozenFrameCount = AtomicInteger(0)

    enum class CheckOutcome {
        READY,
        HEALED,
        DISPLAY_DEAD,
        HEAL_FAILED,
    }

    /**
     * Pre-action health & top-activity check.
     * If [targetPackage] is null or [handedOver] is true, skips app-top enforcement.
     */
    suspend fun ensureReadyBeforeAction(
        displayId: Int,
        targetPackage: String?,
        handedOver: Boolean = false,
    ): CheckOutcome {
        if (displayId < 0 || !displayAlive(displayId)) {
            return CheckOutcome.DISPLAY_DEAD
        }
        if (handedOver || targetPackage.isNullOrBlank()) {
            return CheckOutcome.READY
        }
        val currentTop = topPackageOnDisplay(displayId)
        if (currentTop == targetPackage) {
            return CheckOutcome.READY
        }
        focusLossCount.incrementAndGet()
        healAttempts.incrementAndGet()
        val recovered = runCatching { relaunchTarget(displayId, targetPackage) }.getOrDefault(false)
        if (recovered) {
            healSuccesses.incrementAndGet()
            identicalFrameStreak = 0
        }
        onSelfHealEvent("focus_lost", recovered)
        return if (recovered) CheckOutcome.HEALED else CheckOutcome.HEAL_FAILED
    }

    /**
     * Records the post-action frame hash. Returns true if 2 consecutive frames have identical hashes
     * AND self-healing relaunch succeeded (caller should retry the action once).
     */
    suspend fun onPostActionFrame(
        displayId: Int,
        targetPackage: String?,
        frameHash: Long?,
        changed: Boolean,
        handedOver: Boolean = false,
    ): Boolean {
        if (frameHash == null || handedOver) return false
        if (!changed && lastFrameHash != null && lastFrameHash == frameHash) {
            identicalFrameStreak++
        } else {
            identicalFrameStreak = if (changed) 0 else 1
        }
        lastFrameHash = frameHash

        if (identicalFrameStreak >= FROZEN_FRAME_THRESHOLD && !targetPackage.isNullOrBlank() && displayId >= 0) {
            frozenFrameCount.incrementAndGet()
            healAttempts.incrementAndGet()
            val recovered = runCatching { relaunchTarget(displayId, targetPackage) }.getOrDefault(false)
            if (recovered) {
                healSuccesses.incrementAndGet()
                identicalFrameStreak = 0
            }
            onSelfHealEvent("identical_frame_streak", recovered)
            return recovered
        }
        return false
    }

    fun reset() {
        lastFrameHash = null
        identicalFrameStreak = 0
    }

    companion object {
        const val FROZEN_FRAME_THRESHOLD = 2

        /** Fast 64-bit FNV-1a hash over a luma grid for identical-frame detection. */
        fun hashLumaGrid(grid: IntArray?): Long? {
            if (grid == null || grid.isEmpty()) return null
            var h = -0x340d631b7bdddcdbL
            for (v in grid) {
                h = (h xor v.toLong()) * 0x100000001b3L
            }
            return h
        }
    }
}
