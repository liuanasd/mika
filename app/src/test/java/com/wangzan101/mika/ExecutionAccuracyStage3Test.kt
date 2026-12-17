package com.wangzan101.mika

import com.wangzan101.mika.cloud.DisplaySwitchPolicy
import com.wangzan101.mika.cloud.FrameGeometry
import com.wangzan101.mika.cloud.PlanFrame
import com.wangzan101.mika.cloud.SecondaryFrameFreshnessTracker
import com.wangzan101.mika.cloud.SecondaryPolicy
import com.wangzan101.mika.cloud.SecondarySession
import com.wangzan101.mika.cloud.V2PlanEngine
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stage 3 regression suite:
 * 1. VirtualDisplay freshness tracking rejects stale timed-out frames & invalidates on resize/rotation.
 * 2. Independent Main Display (0) AND VirtualDisplay (>0) coordinate, freshness & receipt parity.
 * 3. Confirmed display switching rejects UNCONFIRMED/NOT_BOUND handoffs & surfaces real failure reasons.
 */
class ExecutionAccuracyStage3Test {

    @After
    fun tearDown() {
        SecondarySession.clearSwitchState()
    }

    @Test
    fun vdFreshnessTrackerRejectsStaleTimeoutAndResetsOnResize() {
        val tracker = SecondaryFrameFreshnessTracker(720, 1600)
        assertTrue(tracker.needsWait(preferFresh = true))
        assertFalse(tracker.isFreshSince(0L))

        // First frame arrives and is consumed.
        val seq1 = tracker.onFrameArrived(720, 1600)
        assertEquals(1L, seq1)
        assertTrue(tracker.isFreshSince(0L))
        tracker.markConsumed(seq1)

        // Post-action capture with preferFresh=true before a new frame arrives:
        // waiting times out -> seq is STILL 1 <= baseline 1 -> MUST report fresh=false!
        val baseline = tracker.baselineSeq()
        assertEquals(1L, baseline)
        assertTrue(tracker.needsWait(preferFresh = true))
        assertFalse("timed-out cached VD frame must NEVER be marked fresh", tracker.isFreshSince(baseline))

        // Real post-action frame arrives -> seq=2 > baseline=1 -> fresh=true.
        val seq2 = tracker.onFrameArrived(720, 1600)
        assertEquals(2L, seq2)
        assertTrue(tracker.isFreshSince(baseline))
        tracker.markConsumed(seq2)

        // Resize/rotation to landscape 1600x720 invalidates stale portrait cache immediately.
        assertTrue(tracker.onResized(1600, 720))
        assertEquals(1600, tracker.width)
        assertEquals(720, tracker.height)
        assertEquals(0L, tracker.currentSeq())
        assertTrue(tracker.needsWait(preferFresh = false))
        assertFalse(tracker.isFreshSince(0L))

        val seqLandscape = tracker.onFrameArrived(1600, 720)
        assertEquals(1L, seqLandscape)
        assertTrue(tracker.isFreshSince(0L))
    }

    @Test
    fun mainAndVirtualDisplayCoordinateAndReceiptRegressionParity() {
        // --- Main Display (Display 0, 1080x2400) ---
        val mainGeo = FrameGeometry.fullDisplay(displayId = 0, width = 1080, height = 2400, taskId = 10, windowId = 10, frameSeq = 1L, fresh = true)
        val (mx, my) = mainGeo.normToScreen(500, 500)
        assertEquals(540, mx)
        assertEquals(1200, my)

        val mainBefore = PlanFrame(
            pkg = "com.tencent.tmgp.cf", version = "1.0", stamp = "shell:0:cf:10:1",
            window = 10, generation = 1L, items = emptyList(),
            localTitleDigest = "dhash:1111111111111111", boundDisplay = 0, geometry = mainGeo,
        )
        val mainAfterNoChange = PlanFrame(
            pkg = "com.tencent.tmgp.cf", version = "1.0", stamp = "shell:0:cf:10:2",
            window = 10, generation = 2L, items = emptyList(),
            localTitleDigest = "dhash:1111111111111111", boundDisplay = 0,
            geometry = mainGeo.copy(frameSeq = 2L, fresh = true),
        )
        assertFalse(V2PlanEngine.didScreenActuallyChange(mainBefore, mainAfterNoChange))
        val mainMiss = V2PlanEngine.classifyGestureOutcome(
            acknowledged = true,
            frameChanged = V2PlanEngine.didScreenActuallyChange(mainBefore, mainAfterNoChange),
            isWriteEffect = false,
            reversibleToggle = false,
        )
        assertEquals("NO_CHANGE", mainMiss.wireResult)
        assertEquals("NO_EFFECT", mainMiss.wireReason)

        // --- VirtualDisplay (Display 7, 720x1600) ---
        val vdGeo = FrameGeometry.fullDisplay(displayId = 7, width = 720, height = 1600, taskId = 20, windowId = 20, frameSeq = 5L, fresh = true)
        val (vx, vy) = vdGeo.normToScreen(500, 500)
        assertEquals(360, vx)
        assertEquals(800, vy)
        assertFalse("Main and VD geometries must never be treated as interchangeable", mainGeo.compatibleWith(vdGeo))

        val vdBefore = PlanFrame(
            pkg = "com.hpbr.bosszhipin", version = "14.0", stamp = "shell:7:boss:20:5",
            window = 20, generation = 5L, items = emptyList(),
            localTitleDigest = "dhash:0000000000000000", boundDisplay = 7, geometry = vdGeo,
        )
        // Stale VD post-action frame (fresh=false -> localTitleDigest cleared to null): MUST NOT be marked APPLIED!
        val vdAfterStale = PlanFrame(
            pkg = "com.hpbr.bosszhipin", version = "14.0", stamp = "shell:7:boss:20:6",
            window = 20, generation = 6L, items = emptyList(),
            localTitleDigest = null, boundDisplay = 7, geometry = vdGeo.copy(frameSeq = 5L, fresh = false),
        )
        assertFalse(
            "stale VD buffer must never register as a screen change",
            V2PlanEngine.didScreenActuallyChange(vdBefore, vdAfterStale),
        )
        val vdStaleDecision = V2PlanEngine.classifyGestureOutcome(
            acknowledged = true,
            frameChanged = V2PlanEngine.didScreenActuallyChange(vdBefore, vdAfterStale),
            isWriteEffect = false,
            reversibleToggle = false,
        )
        assertEquals("NO_CHANGE", vdStaleDecision.wireResult)
        assertEquals("NO_EFFECT", vdStaleDecision.wireReason)

        // Fresh VD post-action frame with real visual change -> APPLIED.
        val vdAfterFreshChanged = PlanFrame(
            pkg = "com.hpbr.bosszhipin", version = "14.0", stamp = "shell:7:boss:20:7",
            window = 20, generation = 7L, items = emptyList(),
            localTitleDigest = "dhash:ffffffffffffffff", boundDisplay = 7,
            geometry = vdGeo.copy(frameSeq = 6L, fresh = true),
        )
        assertTrue(V2PlanEngine.didScreenActuallyChange(vdBefore, vdAfterFreshChanged))
        val vdChangedDecision = V2PlanEngine.classifyGestureOutcome(
            acknowledged = true,
            frameChanged = true,
            isWriteEffect = false,
            reversibleToggle = false,
        )
        assertEquals("APPLIED", vdChangedDecision.wireResult)
    }

    @Test
    fun confirmedDisplaySwitchRejectsUnconfirmedHandoffAndPublishesStateFlow() {
        // Confirmed immediately
        val (ok1, err1) = DisplaySwitchPolicy.evaluateMainHandoff(SecondaryPolicy.Handoff.CONFIRMED, postCheckOnMain = false)
        assertTrue(ok1)
        assertEquals("", err1)

        // Unconfirmed both immediately and after settle -> MUST return false with user-visible reason
        val (ok2, err2) = DisplaySwitchPolicy.evaluateMainHandoff(SecondaryPolicy.Handoff.UNCONFIRMED, postCheckOnMain = false)
        assertFalse("UNCONFIRMED handoff must never silently return true", ok2)
        assertTrue(err2.isNotBlank())

        // Unconfirmed immediately, but confirmed after settle check -> true
        val (ok3, err3) = DisplaySwitchPolicy.evaluateMainHandoff(SecondaryPolicy.Handoff.UNCONFIRMED, postCheckOnMain = true)
        assertTrue(ok3)
        assertEquals("", err3)

        // NOT_BOUND -> false with explicit reason
        val (ok4, err4) = DisplaySwitchPolicy.evaluateMainHandoff(SecondaryPolicy.Handoff.NOT_BOUND, postCheckOnMain = false)
        assertFalse(ok4)
        assertTrue(err4.isNotBlank())

        // Secondary precheck errors
        assertNotNull(DisplaySwitchPolicy.evaluateSecondaryPrecheck(shellReady = false, sensitiveBlocked = false, supported = true, alreadySwitching = false))
        assertNotNull(DisplaySwitchPolicy.evaluateSecondaryPrecheck(shellReady = true, sensitiveBlocked = true, supported = true, alreadySwitching = false))
        assertNotNull(DisplaySwitchPolicy.evaluateSecondaryPrecheck(shellReady = true, sensitiveBlocked = false, supported = false, alreadySwitching = false))
        assertNotNull(DisplaySwitchPolicy.evaluateSecondaryPrecheck(shellReady = true, sensitiveBlocked = false, supported = true, alreadySwitching = true))
        assertNull(DisplaySwitchPolicy.evaluateSecondaryPrecheck(shellReady = true, sensitiveBlocked = false, supported = true, alreadySwitching = false))

        // Visible StateFlow updates for UI (no silent drop before engine init or on failure)
        SecondarySession.reportPendingSwitch(toSecondary = true)
        assertEquals(SecondarySession.DisplaySwitchState.Switching(toSecondary = true), SecondarySession.switchState.value)
        SecondarySession.reportSwitchFailed(toSecondary = true, reason = "内置 Shell 通道未就绪")
        assertEquals(
            SecondarySession.DisplaySwitchState.Failed(toSecondary = true, reason = "内置 Shell 通道未就绪"),
            SecondarySession.switchState.value,
        )
        SecondarySession.clearSwitchState()
        assertEquals(SecondarySession.DisplaySwitchState.Idle, SecondarySession.switchState.value)
    }
}
