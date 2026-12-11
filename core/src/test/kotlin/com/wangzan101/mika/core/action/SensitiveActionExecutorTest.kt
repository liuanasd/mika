package com.wangzan101.mika.core.action

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.run.record.RunSink
import com.wangzan101.mika.core.safety.gate.ConfirmationRequest
import com.wangzan101.mika.core.safety.gate.PendingAction
import com.wangzan101.mika.core.safety.gate.PendingActionStatus
import com.wangzan101.mika.core.safety.gate.PendingActionStore
import com.wangzan101.mika.core.safety.gate.SensitiveActionGate
import com.wangzan101.mika.core.safety.gate.SensitiveActionJournal
import com.wangzan101.mika.core.safety.gate.SensitiveReason
import com.wangzan101.mika.core.safety.guard.OperationGuards
import com.wangzan101.mika.core.screen.uistate.ActionResult
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.execute
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class SensitiveActionExecutorTest {
    private class Screen(var label: String) : ScreenPort by FakeScreen() {
        var taps = 0
        override suspend fun snapshot() = ScreenSnapshot("s1", "test.example",
            listOf(UiElement("@e1", "button", label, 100, 100, listOf(0, 0, 999, 999),
                null, true, false, false)), 1080, 2400)
        override suspend fun peek() = snapshot()
        override suspend fun tapRef(ref: String, snapshotId: String) = ActionResult.Ok(changed = true).also { taps++ }
    }

    private val records = mutableMapOf<String, PendingAction>()
    private suspend fun execute(
        screen: Screen, journal: SensitiveActionJournal? = null, withGate: Boolean = true, onAsk: (ConfirmationRequest) -> String?,
    ): ActionOutcome {
        val tools = toolDispatcher(screen)
        tools.execute(Part.ToolCall("observe", "phone_observe", "{}"))
        if (withGate) tools.sensitiveGate = SensitiveActionGate("r", object : PendingActionStore {
            override fun putIf(id: String, expected: PendingActionStatus?, value: PendingAction): Boolean {
                if (records[id]?.status != expected) return false
                records[id] = value
                return true
            }
        }, journal = journal)
        val executor = ActionExecutor(tools, OperationGuards(), null, gate = {},
            recorder = ActionRecorder(RunSink.NONE), autonomous = true)
        return executor.run(Part.ToolCall("tap", "phone_tap", """{"ref":"@e1","snapshotId":"s1"}"""), Origin.Model(1),
            object : FollowUp {
                override suspend fun approve(request: ConfirmationRequest): ToolExecution? =
                    onAsk(request)?.let { value -> ToolExecution(buildJsonObject { put("hard_release", value) }) }
            })
    }

    @Test fun autonomousModeStillAsksButCannotDispatchClassifiedSensitiveAction() = runTest {
        val screen = Screen("Delete item")
        execute(screen) {
            assertEquals(0, screen.taps)
            assertNotNull(it.hardPending)
            "explicit"
        }
        assertEquals(0, screen.taps)
        assertEquals(PendingActionStatus.REOBSERVE, records.values.single().status)
    }

    @Test fun changedPageWhileWaitingDoesNotDispatchOriginal() = runTest {
        val screen = Screen("Delete item")
        execute(screen) { screen.label = "Delete everything"; "explicit" }
        assertEquals(0, screen.taps)
        assertEquals(PendingActionStatus.REOBSERVE, records.values.single().status)
    }

    @Test fun paymentIsNotDispatchedEvenWithExplicitApproval() = runTest {
        val screen = Screen("确认支付")
        execute(screen) { "explicit" }
        assertEquals(0, screen.taps)
        assertEquals(PendingActionStatus.REOBSERVE, records.values.single().status)
    }

    @Test fun sensitiveConfirmationCannotClaimWalOrDispatch() = runTest {
        val screen = Screen("Delete item")
        var unknown = false
        execute(screen, journal = object : SensitiveActionJournal {
            override suspend fun claim(runId: String, kind: SensitiveReason, targetDigest: String): String {
                error("sensitive approval must never claim a journal action")
            }
            override suspend fun markOutcomeUnknown(runId: String, key: String) { unknown = true }
        }) { "explicit" }
        assertEquals(0, screen.taps)
        assertFalse(unknown)
    }

    @Test fun missingGateCannotAuthorizePaymentOrAccountSecurity() = runTest {
        for (label in listOf("确认支付", "Change your password")) {
            val screen = Screen(label)
            val out = execute(screen, withGate = false) { error("no ordinary approval for a restricted action") }
            assertTrue(out is ActionOutcome.Refused)
            assertEquals(0, screen.taps)
        }
    }

    @Test fun accountSecurityCannotRunAfterExplicitApproval() = runTest {
        val screen = Screen("Change your password")
        execute(screen) { "explicit" }
        assertEquals(0, screen.taps)
        assertEquals(PendingActionStatus.REOBSERVE, records.values.single().status)
    }

    @Test fun refusedApprovalCancelsWithoutDispatch() = runTest {
        val screen = Screen("Delete item")
        assertTrue(execute(screen) { "denied" } is ActionOutcome.Cancelled)
        assertEquals(0, screen.taps)
        assertEquals(PendingActionStatus.CANCELLED, records.values.single().status)
    }
}
