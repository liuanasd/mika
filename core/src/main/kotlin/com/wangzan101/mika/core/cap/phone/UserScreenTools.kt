package com.wangzan101.mika.core.cap.phone

import com.wangzan101.mika.core.action.ActionRisk
import com.wangzan101.mika.core.action.Risk as ApprovalRisk
import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.safety.gate.ConfirmationRequest
import com.wangzan101.mika.core.safety.gate.IrrevAction
import com.wangzan101.mika.core.tool.ArgError
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.Entry
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolDef
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.bool
import com.wangzan101.mika.core.tool.str
import com.wangzan101.mika.core.screen.uistate.action
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** 屏幕切换确认申报的 app 标识前缀: 确认卡片据此识别为「主屏/副屏切换请求」而非某具体 App。 */
const val SCREEN_SWITCH_CONFIRM_PREFIX = "screen_switch:"

/**
 * 接手用户屏上正开着的 App:整个任务挪到 Agent 的屏,停在用户那一页接着做;挪不动时退回在 Agent 的屏上照常打开同一个 App。
 */
internal object TakeUserApp : PhoneTool {
    override val verb = Verb.TakeUserApp
    override val label = "接手你屏幕上的 App"
    override val risk = Risk.Write
    override val entry = Entry.Opens
    override val showsScreenAfter = true
    override val logged = true
    override val def = ToolDef(
        "phone_take_user_app",
        Prompts.tool("phone_take_user_app"),
        mapOf(
            "package" to com.wangzan101.mika.core.tool.str(
                "Optional expected Android package name (e.g. com.hpbr.bosszhipin). If provided and the user's screen shows a different app, the user's app is left untouched.",
            ),
        ),
        emptyList(),
    )

    /** 要接的 App 事先不知道,不先切换屏。 */
    override fun aimAt(o: JsonObject): String? = null

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        ctx.refusedPay = null
        val expected = a.str("package", max = 200)?.trim()?.takeIf { it.isNotEmpty() }
        val r = ctx.action(ctx.phone.screen.takeUserApp(expected))
        if (r.content["ok"] == JsonPrimitive(true)) ctx.appOpened = true
        return r
    }
}

/** 把 Agent 屏上正在用的 App 挪到用户屏的最上面,交还给用户。 */
internal object PresentToUser : PhoneTool {
    override val verb = Verb.PresentToUser
    override val label = "把 App 放回你的屏幕"
    override val risk = Risk.Write
    override val logged = true
    override val def = ToolDef("phone_present_to_user", Prompts.tool("phone_present_to_user"), emptyMap(), emptyList())

    override fun aimAt(o: JsonObject): String? = null

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution = ctx.action(ctx.phone.screen.presentToUser())
}

/**
 * 申请在物理主屏幕(`main`)与后台虚拟副屏(`virtual`)之间切换执行屏幕。
 * 每次切换都必须先由用户在确认卡片或通知上明确点击「允许」，拒绝后直接返回拒批原因，绝不私自切换。
 */
internal object SwitchScreen : PhoneTool {
    override val verb = Verb.SwitchScreen
    override val label = "切换主/副屏"
    override val risk = Risk.Write
    override val entry = Entry.Opens
    override val showsScreenAfter = true
    override val logged = true
    override val sandboxCallable = false
    override val def = ToolDef(
        "phone_switch_screen",
        Prompts.tool("phone_switch_screen"),
        mapOf(
            "mode" to str("Target screen mode: 'main' for physical main screen or 'virtual' for background virtual display."),
            "reason" to str("Short user-facing explanation of why switching screens is needed."),
            "carryCurrentApp" to bool("Whether to move or reopen the current foreground app onto the target screen (default true)."),
        ),
        listOf("mode", "reason"),
    )

    override fun aimAt(o: JsonObject): String? = null

    override fun approvalRisk(args: JsonObject): ApprovalRisk {
        val mode = (args["mode"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
        if (mode != "main" && mode != "virtual") return ApprovalRisk(ActionRisk.Read)
        val reason = (args["reason"] as? JsonPrimitive)?.contentOrNull?.trim()?.take(160).orEmpty()
        val target = if (mode == "main") "切换到物理主屏幕" else "切换到后台虚拟副屏"
        val content = reason.ifBlank {
            if (mode == "main") "需要在物理主屏幕上直接操作当前应用" else "切回后台虚拟副屏继续执行，不打扰你使用主屏"
        }
        return ApprovalRisk(
            level = ActionRisk.Irreversible,
            ask = ConfirmationRequest(IrrevAction.other, target, content, null, "$SCREEN_SWITCH_CONFIRM_PREFIX$mode"),
            alwaysAsk = true,
        )
    }

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val mode = a.str("mode", max = 16)?.trim()?.lowercase()
        if (mode != "main" && mode != "virtual") throw ArgError("mode", "must be 'main' or 'virtual'")
        val carry = a.bool("carryCurrentApp", true)
        val r = ctx.action(ctx.phone.screen.switchScreen(toMainScreen = mode == "main", carryCurrentApp = carry))
        if (r.content["ok"] == JsonPrimitive(true)) {
            ctx.appOpened = true
            ctx.refusedPay = null
        }
        return r
    }
}
