package com.wangzan101.mika.cloud

import org.junit.Assert.*
import org.junit.Test

class SecondaryPolicyTest {
    private fun allowed(on: Boolean = true, sdk: Int = 36, island: Boolean = true, paired: Boolean = true,
                        paused: Boolean = false, root: Boolean = false, uid: Int? = 2000, unlocked: Boolean = true) =
        SecondaryPolicy.available(on, sdk, island, paired, paused, root, uid, unlocked)

    @Test fun onlyOptedInAuthorizedUnlockedOwnerCanOpen() {
        assertTrue(allowed())
        assertFalse(allowed(on = false))
        assertFalse(allowed(sdk = 33))
        assertFalse(allowed(island = false))
        assertFalse(allowed(paired = false))
        assertFalse(allowed(paused = true))
        assertFalse(allowed(root = true))
        assertFalse(allowed(uid = 0))
        assertFalse(allowed(uid = null))
        assertFalse(allowed(uid = 10230))
        assertFalse(allowed(unlocked = false))
    }

    @Test fun closedIsNotThrottledRendering() {
        for (power in listOf(true, false)) for (action in listOf(true, false))
            assertNull(SecondaryPolicy.presentationMs(false, action, power))
        assertTrue(SecondaryPolicy.presentationMs(true, true, false)!! in 34L..41L)
        assertTrue(SecondaryPolicy.presentationMs(true, false, false)!! in 100L..200L)
        assertTrue(SecondaryPolicy.presentationMs(true, true, true)!! >= 100L)
    }

    private val proof = SecondaryPolicy.Proof(2, 7, 11, 19, true, true, true, true, true)
    private fun accepted(before: SecondaryPolicy.Proof? = proof, after: SecondaryPolicy.Proof? = before,
                         opened: Long = 9L, time: Long = 10L, now: Long = 11L) =
        SecondaryPolicy.show(before, after, opened, time, now)

    @Test fun blackUnlessBothEndsAreProvenAndFresh() {
        assertTrue(accepted())
        assertFalse(accepted(null))
        assertFalse(accepted(after = null))
        assertFalse(accepted(proof.copy(display = 0)))
        assertFalse(accepted(proof.copy(task = -1)))
        assertFalse(accepted(proof.copy(window = -1)))
        assertFalse(accepted(proof.copy(publicTree = false)))
        assertFalse(accepted(proof.copy(focused = false)))
        assertFalse(accepted(proof.copy(primaryFocused = false)))
        assertFalse(accepted(proof.copy(bound = false)))
        assertFalse(accepted(proof.copy(exclusive = false)))
        assertFalse(accepted(after = proof.copy(display = 3)))
        assertFalse(accepted(after = proof.copy(task = 8)))
        assertFalse(accepted(after = proof.copy(window = 12)))
        assertFalse(accepted(after = proof.copy(epoch = 20)))
        assertFalse(accepted(time = 8L))
        assertFalse(accepted(time = 12L))
        assertFalse(accepted(now = 250_000_011L))
    }
}
