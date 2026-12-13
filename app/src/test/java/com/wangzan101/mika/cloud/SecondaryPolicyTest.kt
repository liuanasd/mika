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
            assertEquals(0, SecondaryPolicy.previewHz(false, action, power))
        assertEquals(30, SecondaryPolicy.previewHz(true, true, false))
        assertEquals(8, SecondaryPolicy.previewHz(true, false, false))
        assertEquals(5, SecondaryPolicy.previewHz(true, true, true))
    }

    @Test fun producerCadenceDoesNotRoundThirtyFpsDownToTwentyOrGenerateFrames() {
        for (producer in listOf(60, 90, 120, 144)) {
            for (rate in listOf(30, 8, 5, 0)) {
                val cadence = SecondaryPolicy.PreviewCadence()
                val accepted = (0 until producer * 10).count { i ->
                    cadence.due(i * 1_000_000_000L / producer, rate)
                }
                assertEquals("producer=$producer preview=$rate", rate * 10, accepted)
            }
        }
    }

    @Test fun stallsSkipMissedSlotsAndClosingCancelsTheCadence() {
        val cadence = SecondaryPolicy.PreviewCadence()
        assertTrue(cadence.due(0, 30))
        assertTrue(cadence.due(1_000_000_000L, 30))
        assertFalse(cadence.due(1_001_000_000L, 30))
        assertTrue(cadence.due(1_005_000_000L, 5))
        assertFalse(cadence.due(1_060_000_000L, 5))
        assertFalse(cadence.due(2_000_000_000L, 0))
        assertTrue(cadence.due(2_000_000_001L, 30))
        assertFalse(cadence.due(2_000_000_002L, 30))
    }

    @Test fun delayedSurfaceInstallCannotReopenAFoldedOrReplacedPreview() {
        val preview = SecondaryPolicy.PreviewLease()
        val old = preview.begin()
        assertNull(preview.frame)
        preview.detach()
        preview.installed(old)
        assertNull(preview.frame)
        val replacement = preview.begin()
        preview.installed(old)
        assertNull(preview.frame)
        preview.invalidate() // Content changes must not cancel the outstanding surface swap.
        preview.installed(replacement)
        val first = requireNotNull(preview.frame)
        preview.invalidate()
        assertNotSame(first, requireNotNull(preview.frame))
        preview.begin()
        assertNull(preview.frame)
        preview.installed(replacement)
        assertNull(preview.frame)
    }

    @Test fun lastChangeGetsInspectedWhetherItPrecedesOrFollowsWorkerExit() {
        val gate = SecondaryPolicy.InspectionGate()
        assertTrue(gate.request())
        repeat(100) { assertFalse(gate.request()) }
        assertTrue(gate.next())
        assertFalse(gate.request())
        assertTrue(gate.next())
        assertFalse(gate.next())
        assertTrue(gate.request())
        assertFalse(gate.next())
    }

    @Test fun handoffCannotMoveAReplacementTaskOrRetryAnUnknownResult() {
        val requests = mutableListOf<Int>()
        fun move(task: Int) = requests.add(task)
        for (top in listOf(null, 43)) {
            assertEquals(SecondaryPolicy.Handoff.NOT_BOUND, SecondaryPolicy.handoff(7, 42, { top }, ::move))
        }
        assertEquals(SecondaryPolicy.Handoff.NOT_BOUND, SecondaryPolicy.handoff(7, null, { 42 }, ::move))
        assertEquals(SecondaryPolicy.Handoff.NOT_BOUND, SecondaryPolicy.handoff(0, 42, { 42 }, ::move))
        assertTrue(requests.isEmpty())
        assertEquals(SecondaryPolicy.Handoff.UNCONFIRMED,
            SecondaryPolicy.handoff(7, 42, { if (it == 7) 42 else 43 }, ::move))
        assertEquals(listOf(42), requests)
        assertEquals(SecondaryPolicy.Handoff.UNCONFIRMED,
            SecondaryPolicy.handoff(7, 42, { 42 }) { requests.add(it); throw SecurityException() })
        assertEquals(listOf(42, 42), requests)
    }

    @Test fun handoffRequiresTheOriginalTaskOnThePrimaryDisplayAfterMoving() {
        val events = mutableListOf<String>()
        val result = SecondaryPolicy.handoff(7, 42, { events.add("read-$it"); 42 }) {
            events.add("move-$it")
        }
        assertEquals(SecondaryPolicy.Handoff.CONFIRMED, result)
        assertEquals(listOf("read-7", "move-42", "read-0"), events)
        assertEquals(SecondaryPolicy.Handoff.UNCONFIRMED, SecondaryPolicy.handoff(7, 42, { 42 }) { false })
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
