package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.action.ConfirmChoice
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.safety.gate.ConfirmationRequest
import com.wangzan101.mika.core.safety.gate.IrrevAction
import com.wangzan101.mika.core.safety.gate.PendingAction
import com.wangzan101.mika.core.safety.gate.SensitiveReason
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.tool.Outcome
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class SensitiveUserExchangeTest {
    @Test fun onlyExactHardPendingIdCanReleaseWaitingAction() = runTest {
        var state: TaskState = TaskState.Idle
        val user = UserExchange(toolDispatcher(FakeScreen()), null, null, 100,
            utterances = { null }, setState = { state = it }, emit = {}, now = System::currentTimeMillis)
        val pending = PendingAction("fresh-id", "run", 1, "digest", "page", SensitiveReason.DESTRUCTIVE,
            System.currentTimeMillis() + 5_000)
        val request = ConfirmationRequest(IrrevAction.other, "", "", null, "test.example", pending)
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            user.confirm(Outcome.Confirm(request, request.app), 1, TaskState.Running(1, "unit test"))
        }
        assertTrue((state as TaskState.WaitingConfirmation).awaitingHuman)
        assertFalse(user.answerConfirmation(ConfirmChoice.Once))
        assertFalse(user.answerConfirmation(ConfirmChoice.Once, "stale-id"))
        assertTrue(user.answerConfirmation(ConfirmChoice.Once, pending.id))
        assertEquals(JsonPrimitive("explicit"), result.await().content["hard_release"])
        assertTrue(state is TaskState.Running)
        assertFalse(user.answerConfirmation(ConfirmChoice.Once, pending.id))
    }
}
