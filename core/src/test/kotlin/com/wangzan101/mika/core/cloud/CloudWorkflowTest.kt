package com.wangzan101.mika.core.cloud

import com.wangzan101.mika.core.agent.GateReason
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudWorkflowTest {
    private val app = "org.example.settings"
    private val details = "$app:id/details"
    private val home = "$app:id/home"
    private val workflow = CloudWorkflow("settings_info", 1, 80, "ephemeral_workflow_marker", CloudScope(setOf(app), 8, 120, 8),
        CloudPreconditions(app, setOf(home)),
        CloudCompletion(listOf(CloudCheckpoint("details", details)), CloudPostconditions(app, setOf(details)), CloudEvidence(setOf("details"))),
        CloudErrors("switch_model"))

    @Test fun incompleteAnswerOnlyGetsOneCorrection() = runTest {
        var page = screen(home)
        var switches = 0
        val verifier = WorkflowVerifier(workflow)
        val guard = CloudRunGuard(verifier, { page }, {}, switchModel = { switches++ })
        assertTrue(guard.complete() is CompletionCheck.Retry)
        assertTrue(guard.complete() is CompletionCheck.Rejected)
        assertEquals(1, switches)
        assertEquals(CloudOutcome.FALSE_DONE, verifier.terminal(false))
        page = screen(details)
        assertEquals(CompletionCheck.Verified, guard.complete())
        assertEquals(CloudOutcome.VERIFIED_DONE, verifier.terminal(true))
    }

    @Test fun completionRequiresTheCorrectPackageAndFreshEvidence() {
        val verifier = WorkflowVerifier(workflow)
        assertFalse(verifier.installed(setOf("org.example.other")))
        assertEquals("PRECONDITION_SCREEN_MISMATCH", verifier.preconditions(screen(details)))
        assertEquals(null, verifier.preconditions(screen(home)))
        assertTrue(verifier.verifyDone(screen(details).copy(changedDuringRead = true)) is CompletionCheck.Retry)
        assertTrue(verifier.verifyDone(screen(details).copy(packageName = "org.example.other")) is CompletionCheck.Rejected)
        assertEquals(CloudOutcome.OUT_OF_SCOPE, verifier.terminal(false))
    }

    @Test fun pauseInvalidatesPendingActionAndKeepsCheckpoint() = runTest {
        var page = screen(details)
        var pauses = 0
        val verifier = WorkflowVerifier(workflow)
        val guard = CloudRunGuard(verifier, { page }, pause = { setWaiting ->
            setWaiting(TaskState.Held(GateReason("paused", resumable = true, needsYou = true)))
            pauses++
            page = screen(home)
        }, switchModel = {})
        assertEquals(CloudRunGuard.Step.Proceed, guard.beforeModel {})
        page = screen(home, text = "请完成安全验证")
        val input = Part.ToolCall("call", "phone_tap", "{}")
        var state: TaskState? = null
        assertEquals(CloudRunGuard.Step.Reobserve, guard.beforeAction(input, JsonObject(emptyMap()), { state = it }))
        assertTrue((state as TaskState.Held).reason.resumable)
        assertEquals(setOf("details"), verifier.checkpoints)
        assertEquals(1, pauses)
        assertEquals(CloudRunGuard.Step.Proceed, guard.beforeModel {})
        assertTrue(guard.beforeAction(Part.ToolCall("launch", "phone_launch_app", "{}"),
            JsonObject(mapOf("package" to JsonPrimitive("org.example.other"))), {}) is CloudRunGuard.Step.Halt)
    }

    @Test fun telemetryKeepsStructureAndDiscardsEveryFreeTextField() {
        val payload = screen(details, text = "账号 TestUser 13900001234 user@example.test 金额 120.5 聊天验证码 989898")
        val suspicious = payload.elements.single().copy(resourceId = "$app:id/user13900001234")
        val nodes = CloudTelemetry.nodes(payload.copy(elements = payload.elements + suspicious))
        assertEquals(listOf(CloudNode(details, "android.widget.TextView")), nodes)
        val json = CloudWorkflow.wire.encodeToString(CloudFeedback.serializer(),
            CloudFeedback("task-test", CloudOutcome.FAILED, app, "1.0", "UI_STOP", nodes))
        listOf("TestUser", "user@example.test", "13900001234", "120.5", "989898", workflow.systemPrompt).forEach {
            assertFalse(it, json.contains(it))
        }
    }

    @Test fun decodedContractDoesNotSerializeIntoFeedback() {
        val input = CloudWorkflow.wire.encodeToString(CloudWorkflow.serializer(), workflow)
        val restored = CloudWorkflow.wire.decodeFromString(CloudWorkflow.serializer(), input)
        restored.validate(80)
        assertEquals(workflow, restored)
        val feedback = CloudFeedback("test", CloudOutcome.FAILED, app, "1.0", "FAILED")
        assertFalse(CloudWorkflow.wire.encodeToString(CloudFeedback.serializer(), feedback).contains(restored.systemPrompt))
    }

    private fun screen(resource: String, text: String = "Details") = ScreenSnapshot("frame", app, listOf(
        UiElement("@e1", "android.widget.TextView", text, 12, 12, listOf(0, 0, 20, 20), resource, true, false, false),
    ), 400, 800)
}
