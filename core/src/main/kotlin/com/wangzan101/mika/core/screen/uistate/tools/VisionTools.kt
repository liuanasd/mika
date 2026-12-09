package com.wangzan101.mika.core.screen.uistate.tools

import com.wangzan101.mika.core.screen.uistate.ScreenFamily
import com.wangzan101.mika.core.screen.uistate.Located
import com.wangzan101.mika.core.screen.uistate.ScreenDiagnosis
import com.wangzan101.mika.core.prompt.Feedback
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.HINT_PROTECTED
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolDef
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.fail
import com.wangzan101.mika.core.tool.failCode
import com.wangzan101.mika.core.tool.ok
import com.wangzan101.mika.core.tool.str
import com.wangzan101.mika.core.screen.vision.LocateResult
import com.wangzan101.mika.core.screen.vision.ScreenUnavailable
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.wangzan101.mika.core.screen.uistate.described
import com.wangzan101.mika.core.screen.uistate.locatedInfo
import com.wangzan101.mika.core.screen.uistate.locator
import com.wangzan101.mika.core.screen.uistate.session
import com.wangzan101.mika.core.screen.uistate.sessions

/** 看图类工具:要设置里有看图模型(视觉角色)才提供,和主模型能不能看图无关。 */
internal class Describe(f: ScreenFamily) : ScreenTool(f, "describe") {
    override val verb = Verb.Describe
    override val risk = Risk.Read
    // 只问看图模型、不动界面:用户插话时撤掉,先读那句话
    override val yieldsToSteer = true
    override val def by lazy { ToolDef(name,
        describe(),
        mapOf(
            "task" to str("What you want to do on this screen right now, 1-1000 characters."),
            "reason" to str("Why the element list is not enough, 1-300 characters."),
        ), listOf("task", "reason")) }

    override fun usable(ctx: ToolContext) = ctx.sessions[family.id]?.usesOnDemandVision == true || ctx.config.vision != null

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val task = a.str("task", max = 1000)!!
        a.str("reason", max = 300)
        if (ctx.session.usesOnDemandVision) {
            val sight = ctx.session.visionLookup(task, imageContent = true) ?: return fail(
                "vision_unavailable", "Use the current text tree or local OCR. This page could not be safely inspected visually.")
            ctx.described = sight["found"] == JsonPrimitive(true)
            return routedVision(sight)
        }
        if (ctx.config.vision?.circuitOpen == true) {
            return fail(
                "vision_circuit_open",
                "远端视觉模型已连续失败并熔断，请直接读取当前截图、OCR 文字或 SoM 编号框并按坐标点击，勿再调用 $name。",
            )
        }
        if (ctx.session.hasFreshSomScreen() || ctx.session.hasFreshVisualScreen()) {
            return ok {
                put("skipped", true)
                put("reason", "main_model_already_has_screen")
                put("message", "主决策模型已具备视觉能力并已获取当前画面与最新识别信息，无需重复调用远端 $name；请直接根据截图与 somId/坐标操作。")
            }
        }
        val text = try {
            ctx.locator!!.describe(task)
        } catch (e: ScreenUnavailable) {
            return when (e.reason) {
                "protected_content" -> ToolExecution(buildJsonObject {
                    put("ok", false); put("error", "protected_content"); put("protected", true)
                    put("message", HINT_PROTECTED); put("recoverable", true)
                })
                ScreenDiagnosis.DISPLAY_CAPTURE_UNAVAILABLE ->
                    fail(e.reason, e.message ?: Feedback["display_capture_unavailable"], recoverable = false)
                "no_app_open" -> failCode("no_app_open")
                else -> fail(e.reason, e.message ?: Feedback["screen_unavailable"])
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return fail("vision_unavailable", Feedback.format("vision_unavailable", "error" to (e.message ?: e::class.simpleName)))
        }
        ctx.described = true
        return ok { put("description", text) }
    }
}

internal class FindVisually(f: ScreenFamily) : ScreenTool(f, "find_visually") {
    override val verb = Verb.FindVisually
    override val risk = Risk.Read
    override val yieldsToSteer = true
    override val def by lazy { ToolDef(name,
        describe(),
        mapOf(
            "target" to str("What the element is, e.g. the search icon at the top right. 1-120 characters."),
            "text" to str("The element's exact on-screen label, if it has one. 1-60 characters."),
        ), listOf("target")) }

    override fun usable(ctx: ToolContext) = ctx.sessions[family.id]?.usesOnDemandVision == true || ctx.config.vision != null

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val target = a.str("target", max = 120)!!
        val text = a.str("text", max = 60)
        if (ctx.session.usesOnDemandVision) {
            val sight = ctx.session.visionLookup(target, text)
            if (sight?.get("source") == JsonPrimitive("som_vision") && sight["found"] == JsonPrimitive(true)) ctx.described = true
            return if (sight != null) routedVision(sight)
            else ok {
                put("found", false)
                put("reason", "vision_not_needed_or_not_safe")
                put("message", "Use the current text tree/OCR. If resolving this task truly requires image content, request a visual description.")
            }
        }
        return when (val r = ctx.locator!!.locate(target, text?.trim(), allowRemoteVision = !ctx.session.hasFreshSomScreen())) {
            is LocateResult.NotFound -> ok { put("found", false); put("reason", r.reason); put("message", r.message) }
            is LocateResult.Found -> {
                ctx.locatedInfo[r.ref] = Located(target, text?.trim(), r.seen, r.unverified)
                ok {
                    put("found", true); put("ref", r.ref); put("snapshotId", r.snapshotId)
                    put("x", r.x); put("y", r.y)
                    r.box?.let { b -> put("box", JsonArray(b.map(::JsonPrimitive))) }
                    r.seen?.let { put("seen", it) }
                    put("source", r.source)
                    if (r.unverified) put("unverified", true)
                    r.note?.let { put("note", it) }
                }
            }
        }
    }
}

/** Stage timings go to the run record, not the model's next prompt. */
private fun routedVision(sight: JsonObject): ToolExecution {
    val record = sight["visionTiming"]?.let { JsonObject(mapOf("visionTiming" to it)) } ?: JsonObject(emptyMap())
    return ToolExecution(JsonObject(mapOf("ok" to JsonPrimitive(true)) + (sight - "visionTiming")), record = record)
}
