package com.wangzan101.mika.core.cloud

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.OpenAiChatWire
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.PromptCaching
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.ToolSpec
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.JsonArray

/** The only model transport for an assigned cloud task. Each instance is scoped to that task. */
class CloudStepModels internal constructor(
    private val appVersion: AtomicReference<String?> = AtomicReference(),
    private val treeOnly: Boolean = false,
    private val observedNavigation: Boolean = false,
    private val step: suspend (role: String, messages: JsonArray, tools: JsonArray) -> String,
) {
    constructor(api: CloudApi, taskId: String, treeOnly: Boolean = false, observedNavigation: Boolean = false) :
        this(api, taskId, AtomicReference(), treeOnly, observedNavigation)

    private constructor(api: CloudApi, taskId: String, version: AtomicReference<String?>, treeOnly: Boolean, observedNavigation: Boolean) : this(
        version, treeOnly, observedNavigation, { role, messages, tools -> api.step(taskId, role, messages, tools, version.get()) },
    )

    fun targetVersion(version: String) { appVersion.set(version) }

    private enum class StepRole(val wire: String) { Planner("planner"), Fast("fast"), Vision("vision") }

    private val switchOnce = AtomicBoolean(false)
    private val textWire = OpenAiChatWire(vision = false, repairLeakedCalls = false)
    private val imageWire = OpenAiChatWire(vision = true, repairLeakedCalls = false)

    val planner: ChatModel = model(StepRole.Planner)
    val fast: ChatModel = model(StepRole.Fast)
    val vision: ChatModel = model(StepRole.Vision)

    /** Requests a single fast-model attempt when the next planner turn has no image. */
    fun useFastForNextRequest() { switchOnce.set(true) }

    private fun model(defaultRole: StepRole) = object : ChatModel {
        override val name = "cloud:${defaultRole.wire}"
        override val capabilities = Capabilities(
            toolCalls = true, vision = !treeOnly && defaultRole != StepRole.Fast, contextTokens = 32_768,
            reasoning = false, promptCaching = PromptCaching.None, maxImages = 1,
        )

        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            // The relay associates a versioned prompt with the assignment. Local system messages
            // and provider-specific thinking are excluded from the step payload.
            val history = closedHistory(messages)
            val role = when {
                history.any { message -> message.parts.any { it is Part.Image } } -> StepRole.Vision
                defaultRole == StepRole.Planner && switchOnce.compareAndSet(true, false) -> StepRole.Fast
                defaultRole == StepRole.Vision -> StepRole.Planner
                else -> defaultRole
            }
            val codec = if (role == StepRole.Vision) imageWire else textWire
            val ceiling = if (!treeOnly) ALLOWED_TOOLS else if (observedNavigation)
                GeneralExploreBoundary.navigationTools else GeneralExploreBoundary.allowedTools
            val offered = tools.filter { it.name in ceiling }.distinctBy { it.name }
            val result = step(role.wire, JsonArray(history.flatMap { codec.serialize(it, replayReasoning = false) }),
                JsonArray(offered.map(codec::toolJson)))
            val reply = try {
                codec.parse(result)
            } catch (_: ModelError.BadResponse) {
                throw ModelError.BadResponse("INVALID_STEP_RESPONSE")
            }
            val allowed = offered.mapTo(HashSet()) { it.name }
            if (reply.parts.any { it is Part.ToolCall && it.name !in allowed &&
                    !(treeOnly && GeneralExploreBoundary.handoffCategory(it) != null) }) {
                throw ModelError.BadResponse("STEP_TOOL_NOT_ALLOWED")
            }
            return reply
        }
    }

    private fun closedHistory(messages: List<Message>): List<Message> {
        val pendingCalls = HashSet<String>()
        return messages.mapNotNull { message ->
            val parts = when (message.role) {
                Role.System -> return@mapNotNull null
                Role.User -> message.parts.filter { it is Part.Text || (!treeOnly && it is Part.Image) }
                Role.Assistant -> message.parts.filter { part ->
                    part is Part.Text || (part is Part.ToolCall && part.name in ALLOWED_TOOLS && pendingCalls.add(part.id))
                }
                Role.Tool -> message.parts.filter { it is Part.ToolResult && pendingCalls.remove(it.callId) }
            }
            message.copy(parts = parts).takeIf { parts.isNotEmpty() }
        }
    }

    companion object {
        internal val ALLOWED_TOOLS = setOf(
            "phone_launch_app", "phone_open_link", "phone_observe", "phone_tap", "phone_scroll", "phone_swipe",
            "phone_back", "phone_type_text", "phone_press_key", "phone_list_elements", "wait", "phone_screenshot",
            "end_not_done",
        )
    }
}
