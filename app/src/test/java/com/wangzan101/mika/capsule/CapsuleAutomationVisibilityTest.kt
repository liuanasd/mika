package com.wangzan101.mika.capsule

import com.wangzan101.mika.core.agent.FailKind
import com.wangzan101.mika.core.agent.GateReason
import com.wangzan101.mika.core.agent.TaskState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CapsuleAutomationVisibilityTest {
    private val active = TaskState.Running(0, "preparing")

    @Test fun hidesBeforeFirstActionAndWhileAnyRunStillOwnsScreen() {
        assertTrue(capsuleHiddenForAutomation(false, sequenceOf(active)))
        assertTrue(capsuleHiddenForAutomation(false, sequenceOf(TaskState.Cancelled, active)))
    }

    @Test fun restoresAfterCompletionFailureCancellationAndUserWait() {
        val nonRunning = sequenceOf(
            TaskState.Idle,
            TaskState.Succeeded("done"),
            TaskState.Failed("error", FailKind.Environment),
            TaskState.Cancelled,
            TaskState.Held(GateReason("paused", resumable = true)),
            TaskState.WaitingTakeover("test", "your turn"),
            TaskState.WaitingInput("answer required"),
        )
        assertFalse(capsuleHiddenForAutomation(false, nonRunning))
        assertFalse(capsuleHiddenForAutomation(false, emptySequence()))
    }

    @Test fun safePauseRestoresWhileCancellationDrainsAndResumeHidesAgain() {
        assertFalse(capsuleHiddenForAutomation(true, sequenceOf(active)))
        assertTrue(capsuleHiddenForAutomation(false, sequenceOf(active)))
    }
}
