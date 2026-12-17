package com.wangzan101.mika

import com.wangzan101.mika.cloud.PlanFrame
import com.wangzan101.mika.cloud.V2PlanEngine
import com.wangzan101.mika.cloud.VisualGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExecutionAccuracyStage1Test {

    @Test
    fun stage1SixStateReceiptMatrixNeverMarksUnchangedTapAsApplied() {
        // 1. OS accepted touch, screen did NOT change, non-write (e.g. CF Mail icon tap missed):
        //    MUST be NO_CHANGE / NO_EFFECT, NEVER APPLIED!
        val missedNonWrite = V2PlanEngine.classifyGestureOutcome(
            acknowledged = true,
            frameChanged = false,
            isWriteEffect = false,
            reversibleToggle = false,
        )
        assertEquals(V2PlanEngine.Companion.GestureOutcomeState.DISPATCHED_NO_EFFECT, missedNonWrite.state)
        assertEquals("NO_CHANGE", missedNonWrite.wireResult)
        assertEquals("NO_EFFECT", missedNonWrite.wireReason)
        assertFalse(missedNonWrite.keepIssuedLock)

        // 2. OS accepted touch, screen did NOT change, irreversible write (e.g. outbound apply/send):
        //    MUST be UNKNOWN / EFFECT_NOT_OBSERVED with keepIssuedLock=true so it is NEVER replayed!
        val uncertainWrite = V2PlanEngine.classifyGestureOutcome(
            acknowledged = true,
            frameChanged = false,
            isWriteEffect = true,
            reversibleToggle = false,
        )
        assertEquals(V2PlanEngine.Companion.GestureOutcomeState.DISPATCHED_UNCONFIRMED, uncertainWrite.state)
        assertEquals("UNKNOWN", uncertainWrite.wireResult)
        assertEquals("EFFECT_NOT_OBSERVED", uncertainWrite.wireReason)
        assertTrue(uncertainWrite.keepIssuedLock)

        // 3. OS rejected / not dispatched, screen unchanged:
        val notIssued = V2PlanEngine.classifyGestureOutcome(
            acknowledged = false,
            frameChanged = false,
            isWriteEffect = false,
            reversibleToggle = false,
        )
        assertEquals(V2PlanEngine.Companion.GestureOutcomeState.NOT_ISSUED, notIssued.state)
        assertEquals("NO_CHANGE", notIssued.wireResult)
        assertEquals("NOT_ISSUED", notIssued.wireReason)
        assertFalse(notIssued.keepIssuedLock)

        // 4. Screen actually changed -> PAGE_CHANGED / APPLIED:
        val changed = V2PlanEngine.classifyGestureOutcome(
            acknowledged = true,
            frameChanged = true,
            isWriteEffect = true,
            reversibleToggle = false,
        )
        assertEquals(V2PlanEngine.Companion.GestureOutcomeState.PAGE_CHANGED, changed.state)
        assertEquals("APPLIED", changed.wireResult)
        assertEquals("", changed.wireReason)
        assertFalse(changed.keepIssuedLock)
    }

    @Test
    fun stage1MainAndSecondaryDisplayPureVisionChangeDetectionIgnoresMonotonicStamp() {
        for (displayId in listOf(0, 5)) {
            val before = PlanFrame(
                pkg = "com.tencent.tmgp.cf",
                version = "1.0",
                stamp = "shell:$displayId:com.tencent.tmgp.cf:42:10",
                window = 42,
                generation = 10L,
                items = emptyList(),
                visualGate = VisualGate.ELIGIBLE,
                localTitleDigest = "dhash:0000000000000000",
                boundDisplay = displayId,
            )
            // Identical frame with incremented shell generation MUST NOT count as changed!
            val afterSame = PlanFrame(
                pkg = "com.tencent.tmgp.cf",
                version = "1.0",
                stamp = "shell:$displayId:com.tencent.tmgp.cf:42:11",
                window = 42,
                generation = 11L,
                items = emptyList(),
                visualGate = VisualGate.ELIGIBLE,
                localTitleDigest = "dhash:0000000000000001", // 1-bit clock noise (<=3)
                boundDisplay = displayId,
            )
            assertFalse(
                "display=$displayId frozen screen must NOT be treated as changed",
                V2PlanEngine.didScreenActuallyChange(before, afterSame),
            )

            // Distinct visual panel opened (Hamming distance > 3) MUST count as changed!
            val afterOpened = PlanFrame(
                pkg = "com.tencent.tmgp.cf",
                version = "1.0",
                stamp = "shell:$displayId:com.tencent.tmgp.cf:42:12",
                window = 42,
                generation = 12L,
                items = emptyList(),
                visualGate = VisualGate.ELIGIBLE,
                localTitleDigest = "dhash:ff00ff00ff00ff00",
                boundDisplay = displayId,
            )
            assertTrue(
                "display=$displayId visually changed screen MUST be detected",
                V2PlanEngine.didScreenActuallyChange(before, afterOpened),
            )
        }
    }
}
