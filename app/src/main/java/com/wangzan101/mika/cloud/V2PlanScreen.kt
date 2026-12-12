package com.wangzan101.mika.cloud

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.BuildConfig
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.core.cloud.GeneralExploreBoundary
import com.wangzan101.mika.core.safety.gate.SensitiveActionRules
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest

/** A bounded projection. Neither Android nodes, coordinates nor the local digest ever leave the device. */
internal data class PlanControl(
    val ref: String, val resource: String, val text: String, val role: String,
    val clickable: Boolean, val editable: Boolean, val scrollable: Boolean,
    val riskyParent: Boolean, val toggle: Boolean, val navigation: Boolean,
    val filled: Boolean, val search: Boolean, val routineContext: Boolean,
    val valueHash: String?, val path: String,
) {
    fun projected() = buildJsonObject {
        put("ref", ref)
        put("resource_id", resource)
        put("text", text)
        put("role", role)
        put("clickable", clickable)
        put("editable", editable)
        put("scrollable", scrollable)
    }
}

internal class PlanFrame(
    val pkg: String, val version: String, val stamp: String, val window: Int, val generation: Long,
    val items: List<PlanControl>, val id: String = newPlanId(),
    // Local-only. Include candidates omitted from the bounded cloud projection.
    val uncertainCommit: Boolean = true, val filledFields: Int = 0,
) {
    val caps = buildList {
        add("open_app")
        if (items.isNotEmpty()) {
            if (items.any { it.clickable }) add("tap")
            if (items.any { it.editable }) add("input_text")
            if (items.any { it.scrollable }) add("scroll")
            add("back")
            if (items.any { !it.editable && it.text.isNotBlank() }) add("finish")
        }
        add("wait")
        add("observe")
        add("fail")
    }
    fun same(other: PlanFrame) = pkg == other.pkg && window == other.window && generation == other.generation &&
        stamp == other.stamp && items == other.items && version == other.version &&
        uncertainCommit == other.uncertainCommit && filledFields == other.filledFields
    fun target(ref: String) = items.singleOrNull { it.ref == ref }
        ?: throw PlanHalt("UNKNOWN_TARGET", "需要重新识别界面，未执行失效的步骤。", "REJECTED")
}

/** A principal is frozen on the user gesture, not reconstructed from an agent reply. */
internal class V2PlanScreen(
    private val app: MikaApp,
    private val service: ScreenAccessibility,
    private val targets: List<PlanApp>,
    private val goal: String,
    private val current: () -> Boolean,
) {
    private val rid = Regex("""[A-Za-z][A-Za-z0-9_.]*:id/[a-zA-Z_][a-zA-Z_0-9.]{0,78}""")
    private val role = Regex("""[a-zA-Z0-9_.$-]{1,96}""")
    private val searchField = Regex("搜索|查找|筛选|search|filter|query", RegexOption.IGNORE_CASE)
    private val noBody = Regex("content_body|body_text|conversation|chat|sender|contact|phone_number|account|address|nickname|profile|user_name|avatar|mailbox|id_number|url_bar|email|message_body|text_message", RegexOption.IGNORE_CASE)
    private val privileged = Regex("password|credential|pay_|billing|wallet|private_key|otp_|pin_input|captcha|auth_code|verification_code|login_form|cvv", RegexOption.IGNORE_CASE)
    private val navigationRow = Regex("TextView|Preference|MenuItem|CheckedTextView|ListItem|TabView")
    private val privateLabel = Regex("登录以|请输入密码|请登录|用户登录|登录账号|人脸识别|银行卡号|支付确认|验证码|校验码|安全校验|private key|passphrase|verify identity|sign in to|security code|payment method|enter password", RegexOption.IGNORE_CASE)
    private val projectedScalar = Regex("""[\p{L}0-9 .：:/%+()（）、，_-]{1,64}""")
    private val stableId = Regex("title|label|name|summary|subtitle|value|item|toolbar|heading|action|button|menu|desc|folder|breadcrumb|path|storage|number", RegexOption.IGNORE_CASE)
    private val types = setOf(InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
    private fun checkLease() {
        planRequire(current() && service === ScreenAccessibility.instance.value && !app.appAccess.sensitiveUi &&
            !app.phone.smsLogin.privateLoginActive, "SESSION_CHANGED", "设备状态或授权已变化，本次操作已停止。")
    }

    private class Live(val frame: PlanFrame, val nodes: Map<String, AccessibilityNodeInfo>)
    private class Row(val node: AccessibilityNodeInfo, val path: String, val parent: Row?) {
        var dangerous = false
        var descendants = 0
    }

    private fun window(): AccessibilityWindowInfo {
        checkLease()
        val windows = service.windowsOn(Display.DEFAULT_DISPLAY)
        val win = windows.singleOrNull {
            it.isActive && it.isFocused && it.type == AccessibilityWindowInfo.TYPE_APPLICATION
        } ?: throw PlanHalt("WINDOW_UNCERTAIN", "无法确认当前应用窗口。")
        planRequire(windows.none { other -> other.id != win.id && (other.isFocused || other.isActive ||
            (other.layer >= win.layer && (other.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                other.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY))) },
            "WINDOW_OVERLAY", "有其他窗口遮挡，已暂停。")
        return win
    }

    /** Reject secure controls and web surfaces before inspecting labels. Never use screenshots, OCR, SMS or IME text. */
    private fun rows(root: AccessibilityNodeInfo, pkg: String, wid: Int): List<Row> {
        val result = ArrayList<Row>()
        fun visit(node: AccessibilityNodeInfo, path: String, parent: Row?) {
            val cls = node.className?.toString().orEmpty()
            val variation = node.inputType and InputType.TYPE_MASK_VARIATION
            val kind = node.inputType and InputType.TYPE_MASK_CLASS
            val credential = node.isPassword || kind == InputType.TYPE_CLASS_TEXT && variation in types ||
                kind == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            planRequire(!credential && !privileged.containsMatchIn(node.viewIdResourceName.orEmpty()) &&
                cls.isNotBlank() && !cls.contains("WebView", true) && !cls.contains("SurfaceView", true),
                "PROTECTED_SCREEN", "此页面可能含敏感信息或无法安全识别，已停止采集。")
            planRequire(node.windowId == wid && node.packageName?.toString() == pkg &&
                result.size < 720 && path.length < 128 && node.childCount <= 360,
                "SURFACE_UNVERIFIABLE", "无法完整核对当前应用的可见页面。")
            val row = Row(node, path, parent)
            result.add(row)
            for (child in 0 until node.childCount) {
                val item = node.getChild(child) ?: throw PlanHalt("SCREEN_CHANGED", "页面正在变化，未执行操作。")
                visit(item, "$path/$child", row)
            }
        }
        visit(root, "r", null)
        return result
    }

    private fun inspect(launched: String? = null): Live {
        val generation = ScreenAccessibility.windowGeneration()
        val win = window()
        val root = win.root ?: throw PlanHalt("NO_WINDOW", "当前应用没有可核对的页面。")
        val pkg = root.packageName?.toString() ?: throw PlanHalt("NO_PACKAGE", "无法确认当前应用。")
        if (launched != null && pkg != launched) throw PlanHalt("LAUNCH_PENDING", "目标应用尚未进入前台。")
        if (pkg == app.packageName) {
            // No goal drafts, credentials, notifications or card contents from the Mika UI can reach a model.
            return Live(PlanFrame(pkg, BuildConfig.VERSION_CODE.toString(), "entry", win.id, generation, emptyList()), emptyMap())
        }
        val target = targets.singleOrNull { it.pkg == pkg }
            ?: throw PlanHalt("APP_OUTSIDE_GOAL", "当前应用不在本次任务范围内，未读取页面。")
        planRequire(PlanApplications.bind(app, pkg, target.label) == target,
            "APP_CHANGED", "目标应用的签名或版本已变化。")
        val entries = rows(root, pkg, win.id).filter { it.node.isVisibleToUser }
        val digest = MessageDigest.getInstance("SHA-256")
        val display = service.resources.displayMetrics
        val scratch = ArrayList<UiElement>()
        val names = mutableMapOf<Row, String>()
        val values = mutableMapOf<Row, String>()
        val anyInput = entries.any { it.node.isEditable }
        var context = false
        var riskyDialog = false
        for (row in entries) {
            val n = row.node
            val box = Rect().also(n::getBoundsInScreen)
            val resource = n.viewIdResourceName.orEmpty()
            val raw = n.text?.take(321)?.toString().orEmpty()
            val desc = n.contentDescription?.take(321)?.toString().orEmpty()
            val hint = n.hintText?.take(321)?.toString().orEmpty()
            val combined = "$raw $desc $hint"
            val sensitive = PlanPrivacy.protected(combined) || PlanPrivacy.hiddenId(resource)
            planRequire(!GeneralExploreBoundary.isChallenge(combined) && !privateLabel.containsMatchIn(combined) &&
                !(sensitive && (anyInput || entries.size < 10 || n.isFocused)),
                "STOP_PRIVATE_SURFACE", "已在涉及身份、财产或安全验证的页面暂停，未上传该页。")
            val edit = n.isEditable && !n.isShowingHintText
            val shown = if (n.isEditable) hint.ifBlank { desc } else raw.ifBlank { desc }
            val name = shown.trim()
            val className = n.className.toString().substringAfterLast('.')
            val mark = listOf(row.path, resource, className, box.flattenToString(), n.isClickable, n.isEnabled,
                n.isScrollable, n.isCheckable, n.isChecked, n.isEditable, n.isSelected, combined)
            mark.forEach { value ->
                val s = value.toString()
                digest.update((s.length.toString() + ":" + s).toByteArray())
            }
            if (edit && raw.isNotEmpty()) values[row] = planHash(raw.toByteArray())
            val blocked = sensitive || !PlanPrivacy.safeLabel(combined.trim()) || noBody.containsMatchIn(resource)
            // History/status and a native submit are different actions. Validate each alternate
            // accessibility label and each actual ancestor: a harmless title cannot mask a send ID.
            val status = PlanPrivacy.recordSurface(name, className, resource) &&
                listOf(raw, desc, hint).all { it.isBlank() || it.trim() == name }
            val risky = blocked || n.isCheckable || !status &&
                (listOf(raw, desc, hint).any(PlanPrivacy::highRisk) ||
                    PlanPrivacy.highRisk(resource.substringAfterLast('/')))
            if (risky) row.dangerous = true
            if (risky && (n.isClickable || n.isEditable || name.isNotEmpty()) && !n.isCheckable)
                riskyDialog = true
            if (name.isNotEmpty() || risky) {
                var p = row.parent
                while (p != null) {
                    if (risky) p.dangerous = true
                    if (name.isNotEmpty()) p.descendants++
                    if (p.node.isClickable) break
                    p = p.parent
                }
            }
            if (blocked || name.length > 100 || !role.matches(className) || box.width() < 4 || box.height() < 4 ||
                box.left < 0 || box.top < 0 || box.right > display.widthPixels || box.bottom > display.heightPixels + 256) continue
            if (PlanPrivacy.routine(name)) context = true
            val trusted = n.isEditable || n.isClickable || n.isScrollable || goal.contains(name, ignoreCase = true) ||
                (projectedScalar.matches(name) && (stableId.containsMatchIn(resource) || name.length <= 24)) ||
                row.parent?.node?.isClickable == true && name.length <= 32
            if (!trusted) continue
            names[row] = name
            scratch += UiElement("e" + scratch.size, className, name, box.centerX(), box.centerY(), emptyList(),
                resource, n.isClickable, n.isEditable, n.isScrollable, focused = n.isFocused)
        }
        planRequire(scratch.isNotEmpty() && SensitiveActionRules.cloudCaptureAllowed(
            ScreenSnapshot("v2", pkg, scratch, display.widthPixels, display.heightPixels)),
            "NO_SAFE_SURFACE", "未找到能安全提供给云端的页面信息。")
        val live = linkedMapOf<String, AccessibilityNodeInfo>()
        val items = ArrayList<PlanControl>()
        var budget = 0
        for (row in entries) {
            val name = names[row] ?: continue
            val n = row.node
            val cls = n.className.toString().substringAfterLast('.')
            val resource = n.viewIdResourceName.orEmpty().takeIf {
                it.length <= 160 && rid.matches(it) && it.substringBefore(':') in setOf(pkg, "android") &&
                    !PlanPrivacy.hiddenId(it) && PlanPrivacy.safeLabel(it.substringAfter('/'))
            }.orEmpty()
            val parent = generateSequence(row) { it.parent }.take(5).firstOrNull {
                it.node.isClickable || it.node.isScrollable || it.node.isEditable
            }
            val click = parent?.takeIf { it.node.isClickable && it.node.isVisibleToUser && it.node.isEnabled &&
                !it.node.isEditable && !it.node.isScrollable && (it === row || it.descendants <= 3) &&
                it.node.actionList.any { a -> a.id == AccessibilityNodeInfo.ACTION_CLICK } }
            val editable = n.isEditable && n.isEnabled &&
                n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
            val scrollable = n.isScrollable && n.isEnabled && !n.isEditable && !n.isCheckable
            if (name.isBlank() && !editable && !scrollable) continue
            if (items.size >= 72 || budget + name.toByteArray().size + resource.length > 14_000) break
            budget += name.toByteArray().size + resource.length
            val ref = "e" + (items.size + 1)
            val clickable = !editable && !scrollable && name.isNotBlank() && click != null && n.isEnabled
            val node = if (clickable) requireNotNull(click).node else n
            val navigation = navigationRow.containsMatchIn(cls) && !n.isCheckable &&
                (click !== row || !n.isLongClickable && (stableId.containsMatchIn(resource) || n.childCount == 0))
            items += PlanControl(ref, resource, name, cls, clickable, editable, scrollable,
                click?.dangerous == true, node.isCheckable || n.isCheckable, navigation,
                row in values, searchField.containsMatchIn("$resource $name"),
                context && !riskyDialog, values[row], row.path)
            live[ref] = node
        }
        val latest = window()
        planRequire(latest.id == win.id && latest.root?.packageName?.toString() == pkg &&
            ScreenAccessibility.windowGeneration() == generation, "SCREEN_CHANGED", "页面刚刚发生变化，未执行旧动作。")
        checkLease()
        val mark = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        return Live(PlanFrame(pkg, target.version, mark, win.id, generation, items,
            uncertainCommit = riskyDialog, filledFields = values.size), live)
    }

    suspend fun stable(launched: String? = null): PlanFrame = withContext(Dispatchers.IO) {
        var previous: PlanFrame? = null
        // Re-observe a slow launch, never re-issue it. An unexpected package is not read.
        repeat(if (launched == null) 9 else 30) {
            currentCoroutineContext().ensureActive()
            try {
                val frame = inspect(launched).frame
                if (previous?.same(frame) == true) return@withContext frame
                previous = frame
            } catch (e: PlanHalt) {
                if (e.reason !in setOf("SCREEN_CHANGED", "WINDOW_UNCERTAIN", "NO_WINDOW", "WINDOW_OVERLAY", "LAUNCH_PENDING")) throw e
                previous = null
            }
            delay(165)
        }
        throw PlanHalt("UNSTABLE_SCREEN", "页面尚未稳定，已暂停本次任务。")
    }

    /** Bind again just before the only native handoff. No arbitrary gesture, shell, clipboard, URI or IME fallback. */
    suspend fun act(frame: PlanFrame, proposal: PlanProposal, expires: Long, issue: () -> Unit) =
        withContext(Dispatchers.IO) {
            val intent = if (proposal.type == "open_app") {
                val dest = targets.singleOrNull { it.pkg == proposal.packageName }
                    ?: throw PlanHalt("APP_NOT_REQUESTED", "已阻止打开任务以外的应用。", "REJECTED")
                planRequire(PlanApplications.bind(app, dest.pkg, dest.label) == dest,
                    "APP_CHANGED", "目标应用已变化，未执行。")
                dest.launchIntent()
            } else null
            currentCoroutineContext().ensureActive()
            val live = inspect()
            planRequire(frame.same(live.frame), "STALE_FRAME", "规划时页面已变化，本次动作未执行。")
            val node = live.nodes[proposal.targetRef]
            val input = if (proposal.type == "input_text") Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, proposal.text)
            } else null
            val action = when (proposal.type) {
                "tap" -> AccessibilityNodeInfo.ACTION_CLICK
                "input_text" -> AccessibilityNodeInfo.ACTION_SET_TEXT
                "scroll" -> if (proposal.direction == "down") AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                else -> null
            }
            if (action != null) {
                planRequire(node != null && node.windowId == frame.window && node.isVisibleToUser && node.isEnabled &&
                    !node.isPassword && node.packageName?.toString() == frame.pkg &&
                    node.actionList.any { it.id == action }, "NO_ACTION_SUPPORT", "当前控件不支持需要的操作。")
            }
            currentCoroutineContext().ensureActive()
            checkLease()
            planRequire(ScreenAccessibility.windowGeneration() == frame.generation &&
                SystemClock.elapsedRealtime() < expires, "EXPIRED_FRAME", "这一操作已过期，未执行。")
            issue()
            val acknowledged = when {
                intent != null -> { service.startActivity(intent); true }
                action != null -> requireNotNull(node).performAction(action, input)
                proposal.type == "back" -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                else -> false
            }
            if (!acknowledged) throw PlanHalt("RESULT_UNKNOWN", "安卓未确认这次操作，请先核对结果，勿重复操作。", "UNKNOWN")
        }
}
