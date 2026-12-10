package com.wangzan101.mika.core.cloud

import com.wangzan101.mika.core.agent.FailKind
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.tool.LinkPolicy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Runs before inference and before executing a fresh model call. A started pause invalidates that call. */
class CloudRunGuard(
    val verifier: WorkflowVerifier,
    private val observe: suspend () -> ScreenSnapshot?,
    private val pause: suspend ((TaskState?) -> Unit) -> Unit,
    private val manualPause: () -> Boolean = { false },
    private val switchModel: () -> Unit,
) {
    sealed interface Step {
        data object Proceed : Step
        data object Reobserve : Step
        data class Halt(val state: TaskState.Failed) : Step
    }

    private val allowed = verifier.workflow.scope.allowedPackages
    private var lastScreen: ScreenSnapshot? = null
    private var spentActions = 0
    private val collectedNodes = linkedSetOf<CloudNode>()
    var errorCode: String = ""
        private set

    suspend fun beforeModel(wait: (TaskState?) -> Unit): Step = checkSurface(wait)

    suspend fun beforeAction(call: Part.ToolCall, args: JsonObject, wait: (TaskState?) -> Unit): Step {
        verifier.workflow.strictActionPolicy?.let { strict ->
            if (!strict.permitsTool(call.name) || call.name == "phone_tap" && !strict.permitsTapShape(args)) {
                return halt("CLOUD_ACTION_POLICY_DENIED")
            }
        }
        if (call.name !in tools) return halt("CLOUD_TOOL_NOT_ALLOWED", outside = true)
        if (call.name == "phone_launch_app" || call.name == "phone_open_link") {
            val target = (args["package"] as? JsonPrimitive)?.contentOrNull
            if (target !in allowed) return halt("CLOUD_PACKAGE_NOT_ALLOWED", outside = true)
            if (call.name == "phone_open_link") {
                val action = (args["action"] as? JsonPrimitive)?.contentOrNull
                if (action == null || args["uri"] != null || args["url"] != null ||
                    LinkPolicy.check(action, null, target, allowPinnedSettings = true) != null) {
                    return halt("CLOUD_INTENT_NOT_ALLOWED", outside = true)
                }
            }
        }
        // An opening intent can safely run before the task has acquired any app window.
        val canOpen = call.name in setOf("phone_launch_app", "phone_open_link", "phone_observe", "end_not_done")
        val reviewed = checkSurface(wait)
        if (reviewed != Step.Proceed) return reviewed
        val screen = lastScreen
        if (!canOpen && (screen == null || !screen.hasWindow || screen.packageName !in allowed || screen.changedDuringRead || screen.unreadableApp != null)) {
            return halt("CLOUD_SCREEN_UNAVAILABLE")
        }
        return if (consumeAction()) reviewed else halt("CLOUD_STEP_LIMIT")
    }

    fun consumeAction(): Boolean {
        if (spentActions >= verifier.workflow.scope.maxSteps) return false
        spentActions++
        return true
    }

    suspend fun complete(): CompletionCheck = verifier.verifyDone(read()).also { result ->
        when (result) {
            is CompletionCheck.Retry -> {
                errorCode = "FALSE_DONE"
                if (result.switchModel) switchModel()
            }
            is CompletionCheck.Rejected -> errorCode = if (verifier.outcome == CloudOutcome.OUT_OF_SCOPE) "OUT_OF_SCOPE" else "FALSE_DONE"
            CompletionCheck.Verified -> errorCode = ""
        }
    }

    fun evidenceNodes(): List<CloudNode> {
        val required = verifier.workflow.completion.postconditions.requiredResources
        val current = CloudTelemetry.nodes(lastScreen)
        return (current.filter { it.resourceId in required } + current + collectedNodes).distinct().take(80)
    }

    fun halt(code: String, outside: Boolean = false): Step.Halt {
        errorCode = code
        if (outside) verifier.markOutsideScope()
        val detail = when (code) {
            "CLOUD_COOLDOWN_REQUIRED" -> "当前页面显示需要等待，任务已停止。"
            "CLOUD_HARD_STOP" -> "当前页面触发工作流的停止条件。"
            "OUT_OF_SCOPE", "CLOUD_PACKAGE_NOT_ALLOWED" -> "当前应用超出工作流范围。"
            "CLOUD_SCREEN_UNAVAILABLE" -> "无法读取当前页面，任务已停止。"
            "LOGIN_REQUIRED" -> "请先在目标应用中登录，再启动这个工作流。"
            "TARGET_NOT_INSTALLED" -> "请先安装工作流所需的应用。"
            else -> "云端工作流执行已停止。"
        }
        return Step.Halt(TaskState.Failed("$detail ($code)", FailKind.Guard))
    }

    private suspend fun checkSurface(wait: (TaskState?) -> Unit): Step {
        var resumed = false
        while (true) {
            if (manualPause()) {
                pause(wait)
                resumed = true
            }
            when (verifier.inspect(read())) {
                CloudScreenStop.PAUSE -> {
                    pause(wait)
                    resumed = true
                }
                CloudScreenStop.HARD_STOP -> return halt("CLOUD_HARD_STOP")
                CloudScreenStop.COOLDOWN -> return halt("CLOUD_COOLDOWN_REQUIRED")
                CloudScreenStop.OUT_OF_SCOPE -> return halt("OUT_OF_SCOPE", outside = true)
                null -> return if (resumed) Step.Reobserve else Step.Proceed
            }
        }
    }

    private suspend fun read(): ScreenSnapshot? = observe().also { screen ->
        lastScreen = screen
        if (screen?.packageName in allowed && collectedNodes.size < 80) {
            collectedNodes.addAll(CloudTelemetry.nodes(screen).take(80 - collectedNodes.size))
        }
    }

    companion object {
        val tools = CloudStepModels.ALLOWED_TOOLS
        const val RESUMED = "The user returned control. Read the current screen and continue from the verified checkpoints. Discard any action proposed before the pause."
    }
}
