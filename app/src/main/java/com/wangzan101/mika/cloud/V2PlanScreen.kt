package com.wangzan101.mika.cloud

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import android.graphics.Path
import android.graphics.Region
import android.os.Build
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.BuildConfig
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.ControlBorderWindow
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.cap.phone.a11y.GuardedMainDisplay
import com.wangzan101.mika.core.cloud.GeneralExploreBoundary
import com.wangzan101.mika.core.safety.gate.SensitiveActionRules
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement
import com.wangzan101.mika.settings.SafetyPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest

/** Native nodes, pixel positions, owner paths and local digests stay on the phone.
 * Visual observations expose only scrubbed lines and cropped, normalized rectangles. */
internal data class PlanControl(
    val ref: String, val resource: String, val text: String, val role: String,
    val clickable: Boolean, val editable: Boolean, val scrollable: Boolean,
    val hint: String, val checked: Boolean?, val search: Boolean, val path: String,
    val protectedParent: Boolean, val actionLabel: String,
    val surface: String = "",
    // Local only: current native owner of a unique visible list label. Never serialized.
    val navigationOwner: String = "",
    val navigationProbe: String = "",
    val bounds1000: List<Int> = emptyList(),
    // Local-only. Structural equality binds the entire masked canvas, glyph class and exact
    // source bounds, even if a drawing change emitted no accessibility event.
    val glyph: V36Glyphs.Mark? = null,
) {
    // checked is projected only from a real checkable node, its labelled row or a
    // single verified selection container. No package or resource-name test.
    val reversibleControl: Boolean get() = !editable && !protectedParent && checked != null &&
        (role in setOf("Switch", "SwitchCompat", "ToggleButton", "RadioButton", "CheckBox", "CheckedTextView") || clickable)
    fun projected() = buildJsonObject {
        put("ref", ref)
        put("resource_id", resource)
        put("text", text)
        if (editable && hint.isNotBlank()) put("hint", hint)
        checked?.let {
            put("checked", it)
            put("row_ref", path)
        }
        put("role", role)
        if (bounds1000.isNotEmpty()) put("bounds_1000", JsonArray(bounds1000.map { JsonPrimitive(it) }))
        if (surface.isNotEmpty()) put("surface", surface)
        put("clickable", clickable)
        put("editable", editable)
        put("scrollable", scrollable)
    }
}

/** Internal Dev diagnostics only. Never serialize these local admission decisions. */
internal enum class VisualGate {
    ELIGIBLE, DASHBOARD, OBSCURED, API_LEVEL, TREE_INCOMPLETE, EMPTY_NATIVE,
    PRIVATE_APP, SHARE_DENIED, PASSWORD, EDITABLE, BLOCKED_ROW, CHECKABLE,
    INPUT_TYPE, PROTECTED_NODE, PRIVATE_TITLE,
}

internal class PlanFrame(
    val pkg: String, val version: String, val stamp: String, val window: Int, val generation: Long,
    val items: List<PlanControl>, val id: String = newPlanId(),
    val foreground: PlanApp? = null, val nodeCount: Int = 0,
    val visualGate: VisualGate = VisualGate.DASHBOARD,
    val region: Rect? = null,
    val nativeSource: PlanFrame? = null,
    val localTitleDigest: String? = null,
    // Local-only; does not add a control or grant authority to sample a screen.
    val loadingIndicator: Boolean = false,
    val boundDisplay: Int = Display.DEFAULT_DISPLAY,
    val nativeTaps: NativeTapWitness? = null,
) {
    val visualEligible: Boolean get() = visualGate == VisualGate.ELIGIBLE
    val nativeReady: Boolean get() = items.size > 2 && items.any { it.clickable || it.scrollable }
    val obscured: Boolean get() = stamp.startsWith("obscured:")

    // A wait is not evidence of useful progress. Do not let an incidental clock,
    // animation or layout-only change starve the OCR trigger. This comparison
    // never replaces same(), a visual rebind or the final pre-dispatch lease.
    fun sameObservationSurface(prior: PlanFrame): Boolean {
        if (!visualEligible || !prior.visualEligible || pkg != prior.pkg ||
            boundDisplay != prior.boundDisplay || window != prior.window || version != prior.version || foreground != prior.foreground) return false
        val before = prior.nativeSource ?: prior
        val after = nativeSource ?: this
        return after.stamp == before.stamp || after.items == before.items
    }

    val caps = buildList {
        add("open_app")
        val onDashboard = pkg == "com.wangzan101.mika.dev" || pkg == "com.wangzan101.mika"
        if (items.isNotEmpty() || region != null) {
            if (items.isNotEmpty() || region != null) add("tap")
            if (!onDashboard) {
                add("double_tap")
                add("long_press")
                add("drag")
                add("multi_touch")
                add("home")
            }
            if (items.any { it.editable }) add("input_text")
            if (region != null) {
                add("swipe")
            } else if (items.any { it.scrollable }) add("scroll")
            add("back")
            if (items.any { !it.editable && (it.text.isNotBlank() || it.checked != null) }) add("finish")
        }
        add("wait")
        add("observe")
        add("fail")
    }
    fun same(other: PlanFrame) = boundDisplay == other.boundDisplay && pkg == other.pkg && window == other.window &&
        stamp == other.stamp && items == other.items && version == other.version &&
        foreground == other.foreground && region == other.region &&
        visualEligible == other.visualEligible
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
    private val captureAudit: (String) -> Unit,
    private val devPerception: V33DevPerception? = null,
    private val secondary: SecondarySession? = null,
    private val taskId: String,
    private val goalRevision: () -> Int,
) {
    private val rid = Regex("""[A-Za-z][A-Za-z0-9_.]*:id/[a-zA-Z_][a-zA-Z_0-9.]{0,78}""")
    private val role = Regex("""[a-zA-Z0-9_.$-]{1,96}""")
    private val searchField = Regex("搜索|查找|筛选|search|filter|query", RegexOption.IGNORE_CASE)
    private val noBody = Regex("id_number|bank_card|sms_code|otp_code|private_key|password_input|passcode", RegexOption.IGNORE_CASE)
    private val privileged = Regex("password|credential|pay_|billing|wallet|private_key|otp_|pin_input|captcha|auth_code|verification_code|login_form|cvv", RegexOption.IGNORE_CASE)
    private val captchaId = Regex("captcha|verify_slider|geetest|recaptcha", RegexOption.IGNORE_CASE)
    private val privateLabel = Regex("登录以|请输入密码|请登录|用户登录|登录账号|人脸识别|银行卡号|支付确认|验证码|校验码|安全校验|private key|passphrase|verify identity|sign in to|security code|payment method|enter password", RegexOption.IGNORE_CASE)
    private val projectedScalar = Regex("""[\p{L}0-9 .：:/%+()（）、，_-]{1,64}""")
    private val stableId = Regex("title|label|name|summary|subtitle|value|item|toolbar|heading|action|button|menu|desc|folder|breadcrumb|path|storage|number", RegexOption.IGNORE_CASE)
    private val types = setOf(InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
    private fun checkLease() {
        planRequire(current() && service === ScreenAccessibility.instance.value && !app.appAccess.sensitiveUi &&
            !app.phone.smsLogin.privateLoginActive, "SESSION_CHANGED", "设备状态或授权已变化，本次操作已停止。")
    }

    private class Live(
        val frame: PlanFrame,
        val nodes: Map<String, AccessibilityNodeInfo>,
        val taps: Map<String, Row> = emptyMap(),
        val blockedBounds: List<Rect> = emptyList(),
    )
    private class Row(val node: AccessibilityNodeInfo, val path: String, val parent: Row?) {
        private companion object {
            val chromeRole = Regex("toolbar|action_bar|breadcrumb|app_bar|navigation_bar", RegexOption.IGNORE_CASE)
        }
        // Only a single collection boundary proves which index may move. An
        // inner list nested in a moving outer list needs a new observation.
        private val startsItem = parent != null && (node.collectionItemInfo != null ||
            parent.node.isScrollable || parent.node.collectionInfo != null)
        val nestedList: Boolean = parent?.nestedList == true || startsItem && parent?.itemRoot != null
        val itemRoot: NativeTapWitness.Root? = when {
            nestedList -> null
            startsItem && parent != null -> NativeTapWitness.Root(path, parent.node.className.toString(),
                parent.node.viewIdResourceName.orEmpty())
            else -> parent?.itemRoot
        }
        var dangerous = false
        var directlyBlocked = false
        var descendants = 0
        var nestedAction = false
        val chrome = chromeRole.containsMatchIn(node.className.toString() + " " + node.viewIdResourceName.orEmpty().substringAfterLast('/'))
        val inChrome get() = chrome || generateSequence(parent) { it.parent }.take(4).any { it.chrome }
        val labels = mutableListOf<String>()
        var switch: Row? = null
        var radioCount = 0
        var radioChild: Row? = null
        val radio: Boolean get() = node.className?.toString()?.substringAfterLast('.') == "RadioButton"
    }

    // Radios can lose isCheckable when an OEM redraws the theme. Bind selection only
    // within a small, unambiguous option, not its multi-option group.
    private fun radioRow(row: Row): Row? {
        if (row.radio) return row
        if (row.node.isEditable || row.node.isScrollable || (row.node.isCheckable && row.radioCount != 1)) return null
        return sequenceOf(row).plus(generateSequence(row.parent) { it.parent }).take(4)
            .takeWhile { it.parent != null && !it.node.isScrollable && !it.node.isEditable &&
                !it.dangerous && it.radioCount <= 1 && it.descendants <= 4 }
            .firstNotNullOfOrNull { it.radioChild?.takeIf { child -> !child.directlyBlocked } }
    }

    private fun radioLabel(radio: Row): String? =
        generateSequence(radio.parent) { it.parent }.take(3)
            .takeWhile { it.parent != null && !it.node.isScrollable && !it.node.isEditable &&
                !it.dangerous && it.radioCount == 1 && it.descendants <= 4 }
            .firstNotNullOfOrNull { it.labels.distinct().singleOrNull() }

    private fun radioChecked(radio: Row): Boolean =
        radio.node.isChecked || radio.node.isSelected ||
            generateSequence(radio.parent) { it.parent }.take(3)
                .takeWhile { it.parent != null && !it.node.isScrollable && !it.node.isEditable &&
                    !it.dangerous && it.radioCount == 1 && it.descendants <= 4 }
                .any { it.node.isSelected || (it.node.isCheckable && it.node.isChecked) }

    // Before API 33 these two object types come from native pools. Every observation
    // owns its own batch, including discarded nodes and early-return/error paths.
    private class NodeBatch {
        val nodes = ArrayList<AccessibilityNodeInfo>()
        val windows = ArrayList<AccessibilityWindowInfo>()
        @Suppress("DEPRECATION")
        fun release() {
            nodes.forEach { it.recycle() }
            windows.forEach { it.recycle() }
            nodes.clear()
            windows.clear()
        }
    }
    private val batch = ThreadLocal<NodeBatch?>()
    private suspend fun <T> withNodes(block: suspend () -> T): T {
        if (Build.VERSION.SDK_INT >= 33) return block()
        val owned = NodeBatch()
        return withContext(batch.asContextElement(owned)) {
            try { block() } finally { owned.release() }
        }
    }
    private val displayId get() = secondary?.displayId ?: Display.DEFAULT_DISPLAY
    private fun windows() = service.windowsOn(displayId).also { batch.get()?.windows?.addAll(it) }
    private fun own(node: AccessibilityNodeInfo?) = node?.also { batch.get()?.nodes?.add(it) }

    private fun window(): AccessibilityWindowInfo {
        checkLease()
        val windows = windows()
        val dm = secondary?.metrics() ?: service.resources.displayMetrics
        val display = Rect(0, 0, dm.widthPixels, dm.heightPixels)
        fun onDisplay(win: AccessibilityWindowInfo): Rect? =
            Rect().also(win::getBoundsInScreen).takeIf { it.intersect(display) }
        val applications = windows.filter {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION && onDisplay(it) != null
        }
        val active = applications.filter { it.isFocused || it.isActive }
        val anchor = active.filter { it.isFocused }.maxByOrNull { it.layer }
            ?: active.maxByOrNull { it.layer }
            ?: throw PlanHalt("WINDOW_UNCERTAIN", "无法确认当前应用窗口。")
        val anchorBounds = requireNotNull(onDisplay(anchor))
        val owner = own(anchor.root)?.packageName?.toString()
            ?: throw PlanHalt("NO_WINDOW", "当前应用窗口尚未准备好。")
        // After a modal is presented, OEMs can report keyboard focus on the previous
        // activity. Prefer the overlapping top window of that same app; never merge trees.
        val win = applications.asSequence()
            .filter { it.layer >= anchor.layer &&
                onDisplay(it)?.let { b -> Rect.intersects(anchorBounds, b) } == true &&
                own(it.root)?.let { n -> n.windowId == it.id && n.packageName?.toString() == owner } == true }
            .maxByOrNull { it.layer } ?: anchor
        val newBounds = requireNotNull(onDisplay(win))
        planRequire(windows.none { other ->
            other.id != win.id && other.layer >= win.layer &&
                other.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                onDisplay(other)?.let { Rect.intersects(newBounds, it) } == true &&
                (other.isFocused || other.isActive ||
                    other.type == AccessibilityWindowInfo.TYPE_APPLICATION && other.layer > win.layer)
        }, "WINDOW_TRANSITION", "应用窗口正在切换。")
        secondary?.verifyWindow(win)
        return win
    }

    /** Native traversal never uses screenshots/OCR, embedded surfaces, SMS or IME text. */
    private fun rows(root: AccessibilityNodeInfo, pkg: String, wid: Int, omitted: () -> Unit): List<Row> {
        val result = ArrayList<Row>()
        fun visit(node: AccessibilityNodeInfo, path: String, parent: Row?) {
            val cls = node.className?.toString().orEmpty()
            val variation = node.inputType and InputType.TYPE_MASK_VARIATION
            val kind = node.inputType and InputType.TYPE_MASK_CLASS
            val credential = node.isPassword || kind == InputType.TYPE_CLASS_TEXT && variation in types ||
                kind == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            val resName = node.viewIdResourceName.orEmpty()
            val safety = SafetyPreferences.current()
            val blockedByPrivilege = captchaId.containsMatchIn(resName) ||
                (!safety.allowS1 && (credential || privileged.containsMatchIn(resName)))
            planRequire(!blockedByPrivilege,
                "PROTECTED_SCREEN", "涉及凭据、资金或安全验证，已停止采集。")
            // Do not follow foreign windows or opaque embedded views. Their surrounding native
            // chrome (including a genuine skip/close control) can still be inspected.
            if (node.windowId != wid || node.packageName?.toString() != pkg ||
                cls.contains("WebView", true) || cls.contains("SurfaceView", true) ||
                path.length >= 128 || result.size >= 960) { omitted(); return }
            val row = Row(node, path, parent)
            result.add(row)
            for (child in 0 until node.childCount.coerceAtMost(480)) {
                if (result.size >= 960) break
                val item = own(node.getChild(child))
                if (item == null) { omitted(); continue }
                visit(item, "$path/$child", row)
            }
        }
        visit(root, "r", null)
        return result
    }

    private val verifiedLinks = mutableMapOf<String, PlanApp>()
    private data class Handoff(val source: PlanApp, val entry: String?, val until: Long)
    private var handoff: Handoff? = null
    private fun remember(source: PlanApp?, entry: String? = null) {
        handoff = source?.let { Handoff(it, entry, SystemClock.elapsedRealtime() + 7_500L) }
    }
    private fun visualGate(pkg: String, complete: Boolean, entries: List<Row>): VisualGate {
        val allowS1 = SafetyPreferences.current().allowS1
        val nodes = entries.map { row ->
            val n = row.node
            NodeGateInput(
                isPassword = n.isPassword,
                directlyBlocked = row.directlyBlocked,
                protectedNode = com.wangzan101.mika.DevPrivacyFence.protectedNode(n),
                protectedPaneTitle = PlanPrivacy.protected(n.paneTitle?.take(321)?.toString().orEmpty()),
            )
        }
        return evaluateVisualGate(
            sdkInt = Build.VERSION.SDK_INT,
            privateApp = com.wangzan101.mika.DevPrivacyFence.privateApp(pkg),
            canShare = app.appAccess.current().canShare(pkg),
            allowS1 = allowS1,
            nodes = nodes,
        )
    }

    // Strictly local, read-only recovery. A failed traversal never yields actionable nodes.
    private data class NavigationRead(val expected: PlanFrame, val ref: String, val recheck: Boolean)

    private fun sameNavigationSurface(read: NavigationRead, live: Live, first: AccessibilityWindowInfo,
                                      last: AccessibilityWindowInfo): Boolean {
        val frame = live.frame
        if (!first.isFocused || !last.isFocused || !first.isActive || !last.isActive ||
            frame.window != first.id || frame.window != last.id || !frame.visualEligible ||
            !read.expected.same(frame) || read.expected.nodeCount != frame.nodeCount) return false
        val target = live.taps[read.ref] ?: return false
        val control = frame.items.singleOrNull { it.ref == read.ref } ?: return false
        if (!V2Burst.exactRow(frame, control, goal) ||
            clickableParent(target)?.path != control.navigationOwner) return false
        val principal = targets.singleOrNull { it.pkg == frame.pkg } ?: return false
        if (PlanApplications.bind(app, frame.pkg, principal.label) != principal) return false
        val box = Rect().also(target.node::getBoundsInScreen)
        val firstBounds = Rect().also(first::getBoundsInScreen)
        if (box.isEmpty || firstBounds != Rect().also(last::getBoundsInScreen) ||
            !firstBounds.contains(box)) return false
        // No exemptions for our island or an outside overlay if either covers the target.
        // A dedicated, separately authenticated paint-only View is never a touch target.
        return windows().none { other ->
            other.id != last.id && other.layer >= last.layer && !ControlBorderWindow.paintOnly(other) &&
                Rect.intersects(Rect().also(other::getBoundsInScreen), box)
        }
    }

    /** Inspect only the already-bounded native rows. A first OTHER hit by itself tells us
     * nothing about a later credential/financial control or a missing embedded subtree. */
    private fun onlySoftDetour(tree: List<Row>, excluded: String, win: AccessibilityWindowInfo): Boolean {
        if (Build.VERSION.SDK_INT < 34 || !win.isFocused || win.id < 0 || win.displayId != displayId ||
            tree.firstOrNull()?.node?.windowId != win.id) return false
        win.title?.let {
            if (it.length > 320 || !PlanPrivacy.safeLabel(it.toString()) || privateLabel.containsMatchIn(it) ||
                PlanPrivacy.surfaceClass(it.toString()) !in setOf("", "OTHER")) return false
        }
        return ProtectedBack.onlySoft(excluded, tree.first().node.paneTitle?.toString(), tree,
            tree.sumOf { it.node.childCount }) { row ->
            val n = row.node
            if (!n.isVisibleToUser || n.isAccessibilityDataSensitive || n.isPassword || n.isEditable ||
                n.inputType != InputType.TYPE_NULL || n.isCheckable ||
                n.className?.toString() !in setOf("android.widget.FrameLayout", "android.widget.LinearLayout",
                    "android.widget.TextView", "android.widget.RelativeLayout", "android.widget.ScrollView",
                    "android.view.ViewGroup") || com.wangzan101.mika.DevPrivacyFence.protectedNode(n)) return false
            var verdict = ""
            for (label in listOfNotNull(n.text, n.hintText, n.contentDescription, n.paneTitle, n.viewIdResourceName,
                    n.stateDescription, n.error, n.tooltipText, n.containerTitle)) {
                if (label.length > 320 || !PlanPrivacy.safeLabel(label.toString()) ||
                    privateLabel.containsMatchIn(label)) return false
                when (PlanPrivacy.surfaceClass(label.toString())) {
                    "OTHER" -> verdict = "OTHER"
                    "" -> Unit
                    else -> return false
                }
            }
            verdict
        }
    }

    private fun inspect(launched: String? = null, read: NavigationRead? = null, visualRead: Boolean = false,
                        passivePlanningRead: Boolean = false, detour: ProtectedBack.Probe? = null): Live {
        val eventAtStart = if (detour != null) ScreenAccessibility.lastEventUptimeMs(displayId) else 0L
        val generation = ScreenAccessibility.windowGeneration()
        val win = window()
        val root = own(win.root) ?: throw PlanHalt("NO_WINDOW", "当前应用没有可核对的页面。")
        val pkg = root.packageName?.toString() ?: throw PlanHalt("NO_PACKAGE", "无法确认当前应用。")
        val direct = targets.singleOrNull { it.pkg == pkg }?.takeUnless {
            PlanPrivacy.prohibits(goal, it.label) || PlanPrivacy.prohibits(goal, it.pkg)
        }
        if (pkg != app.packageName && PlanApplications.sensitivePackage(app, pkg))
            throw PlanHalt("PROTECTED_SCREEN", "涉及身份、资产或系统授权，请亲自处理。")
        val link = handoff?.takeIf { SystemClock.elapsedRealtime() < it.until }
        val child = if (direct == null && pkg != app.packageName) runCatching {
            PlanApplications.linked(app, pkg, goal, verifiedLinks[pkg], link?.source, link?.entry)
        }.getOrNull()?.also {
            if (verifiedLinks.size < 32) verifiedLinks[pkg] = it
        } else null
        if (launched != null && pkg != launched && child == null)
            throw PlanHalt("LAUNCH_PENDING", "目标应用尚未进入前台。")
        if (launched != null && displayId == Display.DEFAULT_DISPLAY && Build.VERSION.SDK_INT >= 30) {
            // During the launch animation Android can expose a stable root twice
            // while its containing window is still translated off the display.
            // Wait in the bounded launch loop, never clip an off-screen target.
            val panel = service.getSystemService(android.hardware.display.DisplayManager::class.java)
                ?.getDisplay(displayId) ?: throw PlanHalt("NO_WINDOW", "屏幕尚未准备好。")
            val manager = service.createDisplayContext(panel)
                .createWindowContext(android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null)
                .getSystemService(android.view.WindowManager::class.java)
            val bounds = Rect().also(win::getBoundsInScreen)
            planRequire(win.isActive && win.isFocused && !bounds.isEmpty &&
                manager?.maximumWindowMetrics?.bounds?.contains(bounds) == true,
                "WINDOW_TRANSITION", "目标应用窗口正在进入屏幕。")
        }
        if (pkg == app.packageName) {
            // Never collect this app's own text. Report only the root's child count for diagnosis.
            return Live(PlanFrame(pkg, BuildConfig.VERSION_CODE.toString(), "entry", win.id, generation,
                emptyList(), nodeCount = root.childCount), emptyMap())
        }
        val target = direct ?: child ?: run {
            // An unrelated foreground takeover is opaque. Never inspect its controls, project
            // its identity or treat it as evidence; only re-open an existing task entry.
            val local = "obscured:" + planHash(pkg.toByteArray())
            return Live(PlanFrame(app.packageName, BuildConfig.VERSION_CODE.toString(), local, win.id,
                generation, emptyList(), visualGate = VisualGate.OBSCURED), emptyMap())
        }
        if (direct != null) planRequire(PlanApplications.bind(app, pkg, direct.label) == direct,
            "APP_CHANGED", "目标应用的签名或版本已变化。")
        var omitted = false
        val tree = rows(root, pkg, win.id) { omitted = true }
        val complete = tree.size < 960 && tree.none { it.node.childCount > 480 }
        val entries = tree.filter { it.node.isVisibleToUser }
        // Count before projection limits, so a duplicate past the wire budget
        // cannot turn an ambiguous label into a learned tap.
        val visibleLabels = mutableMapOf<String, Int>()
        // An outer header containing a toolbar action is not the tap owner of
        // its passive title. Walk independently of label collection: an icon
        // can be actionable without having a text label.
        for (row in entries) {
            val n = row.node
            if (!n.isCheckable && (n.isClickable || n.isEditable || n.isScrollable)) {
                generateSequence(row.parent) { it.parent }.take(4).forEach { it.nestedAction = true }
            }
        }
        for (radio in entries.filter { it.radio }) {
            generateSequence(radio.parent) { it.parent }.take(3)
                .takeWhile { it.parent != null && !it.node.isEditable && !it.node.isScrollable }
                .forEach { ancestor ->
                    ancestor.radioCount++
                    ancestor.radioChild = radio.takeIf { ancestor.radioCount == 1 }
                }
        }
        val digest = MessageDigest.getInstance("SHA-256")
        val display = secondary?.metrics() ?: service.resources.displayMetrics
        val scratch = ArrayList<UiElement>()
        val names = mutableMapOf<Row, String>()
        val hints = mutableMapOf<Row, String>()
        var loadingIndicator = false
        for (row in entries) {
            val n = row.node
            val box = Rect().also(n::getBoundsInScreen)
            val resource = n.viewIdResourceName.orEmpty()
            val raw = n.text?.take(321)?.toString().orEmpty()
            val desc = n.contentDescription?.take(321)?.toString().orEmpty()
            val hint = n.hintText?.take(321)?.toString().orEmpty()
            val combined = "$raw $desc $hint"
            val sensitive = PlanPrivacy.protected(combined) || PlanPrivacy.hiddenId(resource)
            val isCaptcha = GeneralExploreBoundary.isChallenge(combined) || AntiBanController.isRiskControlPrompt(combined)
            val challenge = isCaptcha || (!SafetyPreferences.current().allowS1 && privateLabel.containsMatchIn(combined))
            val sparse = sensitive && (n.isEditable || entries.size < 10 || n.isFocused)
            if (challenge || sparse) {
                // S1/S2 (challenge/login/password/payment labels) keep the whole-task hold; a sparse
                // profile/account page that is neither is "OTHER" and may be left with BACK.
                val cls = if (challenge) "S1" else PlanPrivacy.surfaceClass("$combined $resource")
                if (BuildConfig.APPLICATION_ID.endsWith(".dev"))
                    android.util.Log.i("MikaPrivacy", "rule=STOP_PRIVATE_SURFACE branch=" +
                        (if (challenge) "CHALLENGE_LABEL" else "SPARSE_SENSITIVE") + " class=" + cls.ifEmpty { "UNKNOWN" })
                if (cls == "OTHER" && detour != null && direct != null && secondary != null &&
                    ScreenAccessibility.windowGeneration() == generation) {
                    try {
                        if (onlySoftDetour(tree, detour.excluded, win)) {
                            detour.witness = secondary.backFocus(direct, win.displayId)?.takeIf {
                                it.generation == generation && it.window == win.id && it.lastEvent == eventAtStart
                            }
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) { /* Keep the original HELD; no proof means no key. */ }
                }
                throw PlanHalt("STOP_PRIVATE_SURFACE", "已在涉及身份、财产或安全验证的页面暂停，未上传该页。",
                    "HELD", privacy = if (cls == "OTHER") "OTHER" else "")
            }
            val name = if (n.isEditable) raw.takeUnless { n.isShowingHintText }.orEmpty()
                else raw.ifBlank { desc }.trim()
            if (!n.isEditable && name.isNotBlank()) {
                val key = V2Burst.normalized(name)
                visibleLabels[key] = (visibleLabels[key] ?: 0) + 1
            }
            val placeholder = if (n.isEditable) hint.ifBlank { desc }.trim().take(96) else ""
            val className = n.className.toString().substringAfterLast('.')
            val mark = listOf(row.path, resource, className, box.flattenToString(), n.isClickable, n.isEnabled,
                n.isScrollable, n.isCheckable, n.isChecked, n.isEditable, n.isSelected, combined)
            mark.forEach { value ->
                val s = value.toString()
                digest.update((s.length.toString() + ":" + s).toByteArray())
            }
            val blocked = !SafetyPreferences.current().allowAllSensitive &&
                (sensitive || !PlanPrivacy.safeLabel(combined.trim(), 960) ||
                    noBody.containsMatchIn(resource.substringAfterLast('/')))
            if (!blocked && !loadingIndicator && !n.isClickable && n.isVisibleToUser &&
                (className == "ProgressBar" || V36Loading.isProgress(name))) loadingIndicator = true
            row.directlyBlocked = blocked
            if (blocked) row.dangerous = true
            var p = row.parent
            while (p != null) {
                if (blocked) p.dangerous = true
                if (name.isNotBlank()) {
                    p.descendants++
                    if (!blocked && p.labels.size < 3) p.labels.add(name)
                }
                if (n.isCheckable) p.switch = row
                if (p.node.isClickable || p.node.isScrollable) break
                p = p.parent
            }
            val clippedName = name.take(160)
            if (blocked || !role.matches(className) || box.width() < 4 || box.height() < 4 ||
                !Rect.intersects(box, Rect(0, 0, display.widthPixels, display.heightPixels + 256))) continue
            // Retain all visible, non-sensitive text nodes (job titles, salaries, companies,
            // filter bars, bottom tabs) even when isClickable=false, alongside interactive widgets.
            val trusted = shouldRetainVisibleNode(
                blocked = blocked,
                name = clippedName,
                isRadio = row.radio,
                isEditable = n.isEditable,
                isCheckable = n.isCheckable,
                isClickable = n.isClickable,
                isScrollable = n.isScrollable,
            )
            if (!trusted) continue
            names[row] = clippedName
            hints[row] = placeholder
            scratch += UiElement("e" + scratch.size, className, clippedName, box.centerX(), box.centerY(), emptyList(),
                resource, n.isClickable, n.isEditable, n.isScrollable, focused = n.isFocused)
        }
        val meaningful = scratch.any(UiElement::meaningful)
        // A missing signature on an empty page is not a positive privacy signal.
        val safetyPolicy = SafetyPreferences.current()
        if (meaningful && !(safetyPolicy.allowS1 && safetyPolicy.allowS2)) planRequire(SensitiveActionRules.cloudCaptureAllowed(
            ScreenSnapshot("v2", pkg, scratch, display.widthPixels, display.heightPixels)),
            "STOP_PRIVATE_SURFACE", "页面暂不可安全采集，请亲自处理。")
        // An eligible native app alone never proves that its pixels are public.
        // V33Visual independently checks window provenance, private surfaces, secure
        // capture failures, masks and text. Unknown/opaque surfaces stay out.
        val gate = visualGate(pkg, complete, entries)
        planRequire(meaningful || gate == VisualGate.ELIGIBLE, "NO_SAFE_SURFACE", "当前窗口暂无可核验的公开内容。")
        val live = linkedMapOf<String, AccessibilityNodeInfo>()
        val taps = linkedMapOf<String, Row>()
        val items = ArrayList<PlanControl>()
        var budget = 0
        // A disabled breadcrumb matching a visible title is location evidence,
        // not a second navigation target. Never guess a sibling by text.
        val disabledLabels = names.filterKeys { !it.node.isEnabled && !it.node.isEditable }
            .values.filter { it.isNotBlank() }.toSet()
        fun heading(row: Row): Boolean = !row.node.isClickable && !row.node.isEditable &&
            !row.node.isCheckable && !row.node.isScrollable &&
            (row.node.isHeading || row.inChrome || names[row].orEmpty() in disabledLabels) &&
            clickableParent(row) == null
        val titleAreas = names.keys.filter { heading(it) && it.node.isEnabled }
            .flatMap { title -> generateSequence(title.parent) { it.parent }.take(3)
                .takeWhile { it.parent != null && !it.node.isScrollable && !it.node.isEditable }.toList() }.toSet()
        fun toolbar(row: Row) = row.inChrome || generateSequence(row.parent) { it.parent }.take(3)
            .takeWhile { !it.node.isScrollable && !it.node.isEditable }
            .any { it in titleAreas && it.nestedAction }
        val windowBounds = Rect().also(win::getBoundsInScreen)
        fun exactOwner(row: Row, owner: Row?, text: String, reject: (String) -> String): String {
            if (!complete) return reject("TREE_LIMIT")
            if (owner == null || owner === row || row.node.isClickable) return reject("NO_PARENT")
            if (owner.nestedAction || owner.dangerous) return reject("UNSAFE_PARENT")
            if (owner.switch != null || owner.radioCount != 0 || owner.node.isCheckable) return reject("TOGGLE")
            if (owner.descendants != owner.labels.size) return reject("LABEL_LIMIT")
            if (row.node.isHeading || row.node.text?.toString()?.trim() != text) return reject("NOT_EXACT_LABEL")
            if (visibleLabels[V2Burst.normalized(text)] != 1) return reject("DUPLICATE")
            val parents = generateSequence(row.parent) { it.parent }.takeWhile { !it.node.isScrollable }
            if (parents.filter { it.node.isClickable }.singleOrNull() !== owner) return reject("MULTI_OWNER")
            if (owner.node.collectionItemInfo == null && generateSequence(owner.parent) { it.parent }
                    .none { it.node.isScrollable || it.node.collectionInfo != null }) return reject("NOT_LIST")
            val titleBox = Rect().also(row.node::getBoundsInScreen)
            val rowBox = Rect().also(owner.node::getBoundsInScreen)
            val x = titleBox.centerX()
            val y = titleBox.centerY()
            if (!windowBounds.contains(x, y) || !rowBox.contains(x, y) ||
                x !in 0 until display.widthPixels || y !in 0 until display.heightPixels) return reject("OFFSCREEN")
            val labels = owner.labels + listOf(owner.node.text, owner.node.contentDescription,
                row.node.contentDescription, owner.node.viewIdResourceName?.substringAfterLast('/'))
                .map { it?.take(161)?.toString().orEmpty() }
            return if (labels.all(PlanPrivacy::safeNavigationPart)) owner.path else reject("UNSAFE_LABEL")
        }
        val ordered = entries.filter { it in names }.sortedByDescending {
            when {
                it.node.isClickable && toolbar(it) || heading(it) -> 5
                it.radio || it.node.isEditable || it.node.isCheckable -> 4
                it.node.isScrollable -> 3
                it.node.isClickable || clickableParent(it) != null -> 2
                else -> 1
            }
        }
        for (row in ordered) {
            val n = row.node
            val cls = n.className.toString().substringAfterLast('.')
            val resource = n.viewIdResourceName.orEmpty().takeIf {
                it.length <= 160 && rid.matches(it) && it.substringBefore(':') in setOf(pkg, "android") &&
                    !PlanPrivacy.hiddenId(it) && PlanPrivacy.safeLabel(it.substringAfter('/'))
            }.orEmpty()
            val click = when {
                !n.isEnabled || heading(row) -> null
                clickableRow(row, row) -> row
                else -> clickableParent(row)
            }
            val editable = n.isEditable && n.isEnabled && (n.isFocusable || n.isFocused || n.isClickable ||
                n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })
            val scrollable = n.isScrollable && n.isEnabled && !n.isEditable && !n.isCheckable
            val toggle = when {
                n.isCheckable -> row
                click?.node?.isCheckable == true -> click
                else -> click?.switch
            }
            val radio = radioRow(row)
            val checked = radio?.let(::radioChecked) ?: toggle?.node?.isChecked ?:
                n.isSelected.takeIf { cls == "ToggleButton" }
            val name = names.getValue(row).ifBlank {
                when {
                    editable || scrollable -> ""
                    radio != null -> radioLabel(radio).orEmpty().take(160)
                    toggle != null -> (click?.labels?.firstOrNull() ?: row.parent?.labels?.firstOrNull())
                        .orEmpty().take(160)
                    else -> ""
                }
            }
            val hint = hints[row].orEmpty()
            if (name.isBlank() && !editable && !scrollable && toggle == null &&
                !(radio === row && resource.isNotBlank())) continue
            val ref = "e" + (items.size + 1)
            val clickable = !editable && !scrollable && n.isEnabled && (click != null || n.isCheckable)
            val node = click?.node?.takeIf { clickable } ?: n
            val actionLabel = listOf(node.viewIdResourceName.orEmpty().substringAfterLast('/'),
                node.contentDescription?.take(160), n.contentDescription?.take(160),
                click?.labels?.joinToString(" ")).filterNotNull().joinToString(" ")
            var navigationProbe = "NOT_ELIGIBLE"
            val navigationOwner = if (clickable && checked == null && resource.isNotBlank() &&
                !toolbar(row) && name.isNotBlank()) {
                exactOwner(row, click, name) { code -> navigationProbe = code; "" }.also {
                    if (it.isNotEmpty()) navigationProbe = "OK"
                }
            } else ""
            val nodeBox = Rect().also(n::getBoundsInScreen)
            val bounds1000 = normalizedBounds1000(
                nodeBox.left, nodeBox.top, nodeBox.right, nodeBox.bottom,
                display.widthPixels, display.heightPixels,
            )
            val control = PlanControl(ref, resource, name, cls, clickable, editable, scrollable,
                hint, checked,
                searchField.containsMatchIn("$resource $name $hint"), row.path,
                click?.dangerous == true, actionLabel, when {
                    !n.isEnabled -> "disabled"
                    heading(row) -> "heading"
                    clickable && toolbar(row) -> "toolbar_action"
                    clickable && click != null && click !== row -> "row_action"
                    else -> ""
                }, navigationOwner = navigationOwner, navigationProbe = navigationProbe,
                bounds1000 = bounds1000)
            val cost = control.projected().toString().toByteArray().size + 1
            if (budget + cost > 33_000) { omitted = true; continue }
            budget += cost
            items += control
            live[ref] = n
            if (clickable || editable) taps[ref] = row
            if (items.size >= 80) { omitted = true; break }
        }
        // Rebinding is optional. An incomplete traversal, unprojected label or
        // opaque nested list cannot establish uniqueness. This does not alter
        // the original same-frame path, privacy gate, projection or wire budget.
        val nativeTaps = if (!complete || omitted || direct == null || items.none { it.clickable }) null else {
            val roots = mutableMapOf<String, NativeTapWitness.Root>()
            val projected = items.mapTo(hashSetOf()) { it.path }
            for (row in entries) {
                if (row.nestedList) { omitted = true; break }
                val root = row.itemRoot ?: continue
                if (row.directlyBlocked || row.node.isEditable || row.path !in projected &&
                    (!row.node.text.isNullOrBlank() || !row.node.contentDescription.isNullOrBlank())) {
                    omitted = true
                    break
                }
                if (row.path in projected) roots[row.path] = root
            }
            NativeTapWitness.capture(NativeTapWitness.Scope(pkg, direct.signer, direct.version.toLong(),
                displayId, win.id, taskId, goalRevision()), items, roots, !omitted)
        }
        val latest = window()
        val sameWindow = latest.id == win.id && own(latest.root)?.packageName?.toString() == pkg
        val currentGeneration = ScreenAccessibility.windowGeneration()
        val raced = currentGeneration != generation
        // A visual rebind still requires a fresh native read. If it races,
        // permit only the same independently proven out-of-crop chrome events
        // as capture itself, never a blanket exemption on the visual branch.
        val visualRace = displayId == Display.DEFAULT_DISPLAY && sameWindow && raced && visualRead && gate == VisualGate.ELIGIBLE &&
            win.isActive && win.isFocused && latest.isActive && latest.isFocused &&
            Rect().also(win::getBoundsInScreen) == Rect().also(latest::getBoundsInScreen)
        val reboundGeneration = if (visualRace) try {
            val bounds = Rect().also(win::getBoundsInScreen)
            val lease = { current() && service === ScreenAccessibility.instance.value &&
                app.appAccess.current().canShare(pkg) }
            if (passivePlanningRead && V36NativeRead.passive(items)) {
                V33VisualWindow.attestNativeRead(service, pkg, win.id, bounds, lease, devPerception, generation)
            } else {
                V33VisualWindow.inspect(service, pkg, win.id, null, lease, audit = devPerception,
                    baseGeneration = generation).takeIf { it.foregroundBits == 3 && it.win == bounds }?.generation
            }
        } catch (_: V33VisualWindow.Refusal) { null }
        else null
        // Benign in-window refresh (dynamic feed, animation, badge or carousel update) on the
        // exact same foreground win.id + pkg without sensitive UI transition: adopt the latest
        // generation instead of failing the frame with SCREEN_CHANGED.
        val benignSameWindowRefresh = sameWindow && raced && read == null && !visualRead &&
            win.isActive && latest.isActive &&
            !app.appAccess.sensitiveUi && !app.phone.smsLogin.privateLoginActive &&
            own(latest.root) != null
        val effectiveGeneration = reboundGeneration ?: if (benignSameWindowRefresh) currentGeneration else generation
        planRequire(sameWindow && (!raced || read != null || reboundGeneration != null || benignSameWindowRefresh),
            "SCREEN_CHANGED", "页面刚刚发生变化，未执行旧动作。")
        checkLease()
        val mark = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        val observation = Live(PlanFrame(pkg, target.version, mark, win.id, effectiveGeneration, items,
            foreground = child, nodeCount = entries.size, visualGate = gate, loadingIndicator = loadingIndicator, boundDisplay = displayId,
            nativeTaps = nativeTaps,
            localTitleDigest = if (gate == VisualGate.ELIGIBLE) {
                val title = latest.title
                when {
                    title == null -> "absent"
                    title.length > 512 -> null
                    else -> planHash(title.toString().toByteArray())
                }
            } else null), live, taps,
            entries.filter { it.directlyBlocked }.map { Rect().also(it.node::getBoundsInScreen) })
        if (read != null && (raced || read.recheck)) {
            planRequire(sameNavigationSurface(read, observation, win, latest), "SCREEN_CHANGED", "页面刚刚发生变化，未执行旧动作。")
            if (raced || ScreenAccessibility.windowGeneration() != generation)
                throw NavigationReadRace(PlanHalt("SCREEN_CHANGED", "页面刚刚发生变化，未执行旧动作。"))
        }
        return observation
    }

    private fun visualLease(frame: PlanFrame) = current() && service === ScreenAccessibility.instance.value &&
        !app.appAccess.sensitiveUi && !app.phone.smsLogin.privateLoginActive &&
        app.appAccess.current().canShare(frame.pkg)

    fun requireVisualCurrent(observation: V33Observation) {
        checkLease()
        planRequire(observation.current(service) { visualLease(observation.frame) },
            "STALE_FRAME", "画面已发生变化，未使用旧的屏幕内容。")
    }

    /** Escalate once per stable observation, not once per native poll. There is
     * no visual fallback for a private/unknown foreground or an editable page.
     * Only the scrubbed, bounded OCR projection may survive a request. */
    suspend fun observe(
        frame: PlanFrame, force: Boolean, wantImage: Boolean, rebind: Boolean = false,
        refreshAllowed: (() -> Boolean)? = null,
        settleAfterAction: Boolean = false,
    ): V33Observation {
        planRequire(frame.boundDisplay == displayId, "STALE_FRAME", "任务所在的屏幕已更改。")
        // L2/L3 operate on the primary display only. Never substitute its pixels for a
        // virtual page, even when an unrelated main-screen app has an identical package.
        if (displayId != Display.DEFAULT_DISPLAY) {
            planRequire(!rebind && frame.region == null, "STALE_FRAME", "请重新核验副屏。")
            if (frame.items.isEmpty()) throw PlanHalt("SECONDARY_HANDOFF", "此页需要主屏，已暂停。", "HELD")
            return V33Observation(frame)
        }
        val expected = frame.nativeSource ?: frame
        if (!expected.visualEligible || expected.obscured || expected.pkg == app.packageName ||
            !force && expected.nativeReady) {
            planRequire(!rebind, "STALE_FRAME", "屏幕内容已失效。")
            return V33Observation(expected)
        }
        // Before API 34 only whole-display screenshots exist. Retire the secure paint
        // window once for this task; never treat it as an invisible layer on that path.
        if (Build.VERSION.SDK_INT < 34 && !rebind && withContext(Dispatchers.Main.immediate) {
                com.wangzan101.mika.capsule.ControlBorder.retireForLegacyCapture()
            }) {
            delay(165L)
            checkLease()
        }
        val fence = if (!rebind && frame.region == null && refreshAllowed?.invoke() == true)
            V33ReadFence(app.cloud.screenIdentity(), service.cloudConnection, GuardedMainDisplay.guardedEpoch(),
                app.appAccess.current().revision, expected.localTitleDigest) else null
        var retrying = false
        var samples = 0
        var waiting: V36Loading.Reason? = null
        var loadingBounds: Rect? = null
        // No old image, nodes, actionable projection or coordinate is kept during the delay.
        suspend fun targetBounds(): Rect = withNodes {
            val w = window()
            planRequire(w.id == expected.window && w.isActive && w.isFocused &&
                own(w.root)?.packageName?.toString() == expected.pkg, "STALE_FRAME", "加载时前台窗口已变化。")
            Rect().also(w::getBoundsInScreen)
        }
        while (true) {
            val previousWait = waiting
            if (previousWait != null) {
                waiting = null
                devPerception?.loading(previousWait, samples)
                val start = SystemClock.elapsedRealtime()
                delay(V36Loading.WAIT_MS)
                currentCoroutineContext().ensureActive()
                checkLease()
                planRequire(refreshAllowed?.invoke() == true && targetBounds() == loadingBounds,
                    "STALE_FRAME", "任务或窗口已变化。")
                devPerception?.resampled(samples, SystemClock.elapsedRealtime() - start)
            } else if (retrying) {
                devPerception?.stage(V33DevPerception.Stage.FRESH_READ)
                delay(120L)
                planRequire(refreshAllowed?.invoke() == true, "STALE_FRAME", "任务已变化。")
            }
            currentCoroutineContext().ensureActive()
            checkLease()
            // This one read can only return passive L1 labels. Every visual capture and
            // action rebind below must independently pass the original public-anchor gate.
            val passiveRead = !rebind && !settleAfterAction && samples == 0 && fence != null &&
                refreshAllowed?.invoke() == true && V36NativeRead.passive(expected.items) &&
                fence.matches(app.cloud.screenIdentity(), service.cloudConnection, GuardedMainDisplay.guardedEpoch(),
                    app.appAccess.current().revision, expected.localTitleDigest)
            val native = withNodes { inspect(visualRead = true, passivePlanningRead = passiveRead).frame }
            if (passiveRead) planRequire(native.localTitleDigest == expected.localTitleDigest &&
                refreshAllowed?.invoke() == true && fence?.matches(app.cloud.screenIdentity(), service.cloudConnection,
                    GuardedMainDisplay.guardedEpoch(), app.appAccess.current().revision, native.localTitleDigest) == true,
                "STALE_FRAME", "任务或窗口已变化。")
            fun principalMatches() = fence != null && refreshAllowed?.invoke() == true &&
                fence.matches(app.cloud.screenIdentity(), service.cloudConnection,
                    GuardedMainDisplay.guardedEpoch(), app.appAccess.current().revision, native.localTitleDigest)
            if (samples == 0) {
                planRequire(native.same(expected), "STALE_FRAME", "视觉识别前页面已发生变化。")
            } else {
                // A progress bar may disappear or be replaced by real L1 controls. This is
                // a NEW read in the same task, never a rebind of a previously issued target.
                planRequire(principalMatches() && native.pkg == expected.pkg && native.window == expected.window &&
                    native.version == expected.version && native.foreground == expected.foreground &&
                    native.visualEligible && !native.obscured && targetBounds() == loadingBounds,
                    "STALE_FRAME", "加载时前台窗口已变化。")
                if (native.nativeReady) return V33Observation(native)
            }
            fun sameLease() = visualLease(native) && (samples == 0 && !retrying || principalMatches())
            suspend fun validate() {
                val now = withNodes { inspect(visualRead = true).frame }
                planRequire(sameLease() && now.same(native) &&
                    (samples == 0 && !retrying || now.localTitleDigest == native.localTitleDigest), "STALE_FRAME", "视觉识别期间页面已发生变化。")
            }
            planRequire(sameLease(), "STALE_FRAME", "无法核验当前画面。")
            val visual = V33Visual.capture(service, expectedPackage = native.pkg, expectedWindow = native.window,
                wantImage = wantImage, leaseValid = ::sameLease, audit = devPerception, baseGeneration = native.generation,
                rebindIcons = rebind && frame.items.any { it.glyph != null })
            var retained = false
            try {
                currentCoroutineContext().ensureActive()
                checkLease()
                captureAudit(visual.status)
                if (BuildConfig.APPLICATION_ID.endsWith(".dev") &&
                    visual.status in setOf("STOP_PRIVATE_SURFACE", "PROTECTED_SCREEN", "SECURE_WINDOW"))
                    android.util.Log.i("MikaPrivacy", "rule=" + visual.status + " branch=VISUAL class=" +
                        (if (visual.detail == CaptureDetail.PRIVATE_SOFT) "OTHER" else "S1S2_OR_UNCLASSIFIED"))
                when (visual.status) {
                    "STOP_PRIVATE_SURFACE" -> throw PlanHalt("STOP_PRIVATE_SURFACE", "当前页面涉及隐私，请亲自处理。",
                        "HELD", privacy = if (visual.detail == CaptureDetail.PRIVATE_SOFT) "OTHER" else "")
                    "PROTECTED_SCREEN", "SECURE_WINDOW" -> throw PlanHalt("PROTECTED_SCREEN", "当前页面受保护，请亲自处理。",
                        "HELD", privacy = if (visual.detail == CaptureDetail.PRIVATE_SOFT) "OTHER" else "")
                    "WINDOW_CHANGED" -> {
                        if (!settleAfterAction && fence?.retry(visual.detail, principalMatches(),
                                native.generation != ScreenAccessibility.windowGeneration()) == true) {
                            // finally closes the old result before any delay or new capture.
                            retrying = true
                            continue
                        }
                        throw PlanHalt("STALE_FRAME", "识别期间窗口已变化。")
                    }
                }
                if (visual.status == "OK") {
                    validate()
                    planRequire(V33Visual.current(service, visual, ::sameLease),
                        "STALE_FRAME", "屏幕内容已改变，正在重新识别。")
                }
                if (fence != null) {
                    val reason = V36Loading.reason(visual.status,
                        native.items.any { it.clickable || it.scrollable || it.editable },
                        native.loadingIndicator || visual.loadingHint,
                        visual.detail == CaptureDetail.NO_PUBLIC_ANCHOR ||
                            Build.VERSION.SDK_INT >= 34 && visual.detail == CaptureDetail.UNIFORM_BITMAP)
                    if (reason != null) {
                        val retry = V36Loading.nextAttempt(samples, reason, principalMatches())
                        if (retry != null) {
                            val bounds = targetBounds()
                            planRequire(!bounds.isEmpty && (loadingBounds == null || loadingBounds == bounds),
                                "STALE_FRAME", "加载时窗口已变化。")
                            loadingBounds = bounds
                            waiting = reason
                            samples = retry
                            continue // finally closes and scrubs the last image BEFORE the wait
                        }
                        if (reason == V36Loading.Reason.PROGRESS)
                            throw PlanHalt("NO_SAFE_SURFACE", "页面仍在加载，请就绪后继续。", "HELD")
                    }
                }
                if (visual.status == "OK") {
                    val projected = V33PlanProjection.project(native, visual)
                    if (projected != null) {
                        if (rebind) planRequire(frame.same(projected), "STALE_FRAME", "当前画面与规划时已不同。")
                        retained = true
                        return V33Observation(projected, visual)
                    }
                    captureAudit("PROJECTION_REJECTED")
                }
                if (rebind) throw PlanHalt("STALE_FRAME", "无法再次确认原来的屏幕目标。")
                if (native.items.isEmpty()) throw PlanHalt("NO_SAFE_SURFACE", "没有可核验的屏幕内容，请接管后继续。", "HELD")
                return V33Observation(native)
            } finally {
                if (!retained) visual.close()
            }
        }
    }

    // Re-read OCR after a visual action when the native tree is unchanged.
    // Never treat switching L1/L3 by itself as proof of a side effect.
    suspend fun afterVisual(prior: PlanFrame, fresh: PlanFrame,
                            settleAllowed: (() -> Boolean)? = null): PlanFrame {
        if (prior.region == null || fresh.obscured || prior.pkg != fresh.pkg ||
            !fresh.visualEligible || prior.stamp != fresh.stamp && fresh.items.isNotEmpty()) return fresh
        // A separate read-only post-action wait, never a replay of the action or a
        // replacement for the receipt. Recovery deliberately supplies no retry lease.
        // Keep icons comparable across the transition. This read never uploads a frame.
        return observe(fresh, force = true, wantImage = prior.items.any { it.role == "VisualRegion" },
            refreshAllowed = settleAllowed, settleAfterAction = true).use { it.frame }
    }

    private fun visualPreflight(
        live: Live, observation: V33Observation, proposal: PlanProposal, expires: Long, area: Rect, x: Int, y: Int,
    ) {
        val frame = observation.frame
        checkLease()
        val win = window()
        val bounds = Rect().also(win::getBoundsInScreen)
        val display = secondary?.metrics() ?: service.resources.displayMetrics
        planRequire(win.id == frame.window && own(win.root)?.packageName?.toString() == frame.pkg &&
            bounds.contains(area) && Rect(0, 0, display.widthPixels, display.heightPixels).contains(area) &&
            live.blockedBounds.none { Rect.intersects(it, area) } &&
            windows().none { other ->
                other.id != win.id && other.layer >= win.layer && !ControlBorderWindow.paintOnly(other) &&
                    Rect.intersects(Rect().also(other::getBoundsInScreen), area)
            }, "WINDOW_TRANSITION", "屏幕目标暂时被遮挡。")
        val item = frame.target(proposal.targetRef)
        PlanPrivacy.guardVisual(goal, item, proposal.type)
        // An OCR line cannot disguise a disabled, protected or differently
        // labelled native action at the same point.
        for ((ref, node) in live.nodes) {
            if (!Rect().also(node::getBoundsInScreen).contains(x, y)) continue
            val bound = live.frame.target(ref)
            if (bound.scrollable && !bound.clickable) continue
            planRequire(node.isVisibleToUser && node.isEnabled && !node.isPassword && !node.isEditable &&
                !node.isCheckable && node.packageName?.toString() == frame.pkg && node.windowId == frame.window,
                "STALE_FRAME", "屏幕目标已变化。")
            val effect = PlanPrivacy.guard(goal, bound, null)
            if (bound.clickable || effect) planRequire(
                V2Burst.normalized(bound.text) == V2Burst.normalized(item.text) &&
                    (!effect || proposal.type == "tap" && PlanPrivacy.guard(goal, item, null)),
                "NO_ACTION_SUPPORT", "屏幕与控件目标不一致。")
        }
        planRequire(SystemClock.elapsedRealtime() < expires &&
            observation.current(service) { visualLease(frame) }, "STALE_FRAME", "当前画面已过期。")
    }

    /** Require two matching observations. A stable pre-change frame immediately following
     * ACTION_CLICK / ACTION_SET_TEXT is not necessarily the final, asynchronous post-state. */
    suspend fun stable(
        launched: String? = null,
        repeatFrame: Boolean = true,
        detour: ProtectedBack.Probe? = null,
        ready: (PlanFrame) -> Boolean = { true },
    ): PlanFrame = withContext(Dispatchers.IO) {
        var previous: PlanFrame? = null
        var latestValid: PlanFrame? = null
        // Re-observe a slow launch, never re-issue it. An unexpected package is not read.
        val rounds = if (launched == null) 22 else 42
        var last: PlanHalt? = null
        var waitedForTransition = false
        repeat(rounds) { attempt ->
            currentCoroutineContext().ensureActive()
            try {
                // If Android silently declined the launch, the last observations must describe
                // the actual previous app rather than fabricate a successful transition.
                val frame = withNodes { inspect(launched.takeIf { attempt < rounds - 4 }, detour = detour).frame }
                latestValid = frame
                if ((!repeatFrame || previous?.same(frame) == true) && (ready(frame) || attempt == rounds - 1))
                    return@withContext frame
                previous = frame
                last = null
            } catch (e: PlanHalt) {
                if (e.reason !in setOf("SCREEN_CHANGED", "WINDOW_UNCERTAIN", "NO_WINDOW", "WINDOW_TRANSITION",
                        "LAUNCH_PENDING", "NO_SAFE_SURFACE", "NO_PACKAGE")) throw e
                previous = null
                last = e
                if (e.reason == "WINDOW_TRANSITION" && !waitedForTransition) {
                    waitedForTransition = true
                    delay(700)
                }
            }
            delay(165)
        }
        // Poll budget reached: if the screen is dynamic (carousel/feed/popup animation) and we
        // already captured a valid live frame, hand the freshest frame to cloud for replanning
        // rather than killing the task with SCREEN_CHANGED / UNSTABLE_SCREEN.
        val finalFresh = runCatching {
            withNodes { inspect(launched = null, detour = detour).frame }
        }.getOrNull()
        if (finalFresh != null) return@withContext finalFresh
        if (latestValid != null && last?.reason != "WINDOW_TRANSITION") return@withContext latestValid!!
        if (last?.reason == "WINDOW_TRANSITION")
            throw PlanHalt("WINDOW_TRANSITION", "窗口持续切换，等待你接管。", "HELD")
        throw last ?: PlanHalt("UNSTABLE_SCREEN", "页面尚未稳定，未执行旧步骤。")
    }

    private fun clickableRow(row: Row, target: Row): Boolean = row.node.run {
        isClickableCardRow(
            isClickable = isClickable,
            isVisibleToUser = isVisibleToUser,
            isEnabled = isEnabled,
            isPassword = isPassword,
            isEditable = isEditable,
            isScrollable = isScrollable,
            isSelf = row === target,
            dangerous = row.dangerous,
            allowS1 = SafetyPreferences.current().allowS1,
        )
    }

    private fun clickableParent(target: Row): Row? = generateSequence(target.parent) { it.parent }
        .take(8).takeWhile { !it.node.isEditable && !it.node.isScrollable && it.node.isEnabled &&
            it.node.isVisibleToUser && !it.directlyBlocked && (SafetyPreferences.current().allowS1 || !it.node.isPassword) }
        .firstOrNull { clickableRow(it, target) }

    internal companion object {
        internal data class NodeGateInput(
            val isPassword: Boolean = false,
            val directlyBlocked: Boolean = false,
            val protectedNode: Boolean = false,
            val protectedPaneTitle: Boolean = false,
        )

        /**
         * Pure-JVM visual capture gate.
         * Removes legacy TREE_INCOMPLETE / EMPTY_NATIVE / EDITABLE / CHECKABLE / INPUT_TYPE blocks
         * so games (empty tree), complex feeds (incomplete tree), and normal pages with search bars
         * or tabs/checkboxes all return ELIGIBLE for L2 multimodal VLM screenshots.
         */
        internal fun evaluateVisualGate(
            sdkInt: Int,
            privateApp: Boolean,
            canShare: Boolean,
            allowS1: Boolean,
            nodes: List<NodeGateInput>,
        ): VisualGate {
            if (sdkInt < 30) return VisualGate.API_LEVEL
            if (!allowS1 && privateApp) return VisualGate.PRIVATE_APP
            if (!canShare) return VisualGate.SHARE_DENIED
            if (!allowS1) {
                for (n in nodes) {
                    when {
                        n.isPassword -> return VisualGate.PASSWORD
                        n.directlyBlocked -> return VisualGate.BLOCKED_ROW
                        n.protectedNode -> return VisualGate.PROTECTED_NODE
                        n.protectedPaneTitle -> return VisualGate.PRIVATE_TITLE
                    }
                }
            }
            return VisualGate.ELIGIBLE
        }

        /**
         * Removes legacy !nestedAction and descendants <= 4 blocks so complex job/product/feed
         * cards with 10+ children and nested X/favorite buttons remain clickable targets.
         */
        internal fun isClickableCardRow(
            isClickable: Boolean,
            isVisibleToUser: Boolean,
            isEnabled: Boolean,
            isPassword: Boolean,
            isEditable: Boolean,
            isScrollable: Boolean,
            isSelf: Boolean,
            dangerous: Boolean,
            allowS1: Boolean = false,
        ): Boolean = isClickable && isVisibleToUser && isEnabled &&
            (allowS1 || !isPassword) && !isEditable && !isScrollable &&
            (isSelf || !dangerous)

        internal fun shouldRetainVisibleNode(
            blocked: Boolean,
            name: String,
            isRadio: Boolean,
            isEditable: Boolean,
            isCheckable: Boolean,
            isClickable: Boolean,
            isScrollable: Boolean,
        ): Boolean {
            if (blocked) return false
            return isRadio || isEditable || isCheckable || isClickable || isScrollable || name.isNotBlank()
        }

        internal fun normalizedBounds1000(
            left: Int, top: Int, right: Int, bottom: Int, screenW: Int, screenH: Int,
        ): List<Int> {
            if (screenW <= 0 || screenH <= 0 || right <= left || bottom <= top) return emptyList()
            val l = ((left.coerceIn(0, screenW).toLong() * 1000L) / screenW).toInt().coerceIn(0, 999)
            val t = ((top.coerceIn(0, screenH).toLong() * 1000L) / screenH).toInt().coerceIn(0, 999)
            val r = ((right.coerceIn(0, screenW).toLong() * 1000L) / screenW).toInt().coerceIn(l + 1, 1000)
            val b = ((bottom.coerceIn(0, screenH).toLong() * 1000L) / screenH).toInt().coerceIn(t + 1, 1000)
            return listOf(l, t, r, b)
        }
    }

    /** Do not use a cloud-provided coordinate. A gesture belongs to the exact currently bound node. */
    private fun gestureFor(live: Live, row: Row): GestureDescription? {
        val bounds = Rect().also(row.node::getBoundsInScreen)
        val (x, y) = AntiBanController.jitterPoint(bounds, SafetyPreferences.current().antiBanEnabled)
        val display = secondary?.metrics() ?: service.resources.displayMetrics
        if (bounds.width() < 4 || bounds.height() < 4 || x !in 0 until display.widthPixels ||
            y !in 0 until display.heightPixels || live.blockedBounds.any { it.contains(x, y) }) return null
        val win = window()
        if (win.id != live.frame.window || !Rect().also(win::getBoundsInScreen).contains(x, y)) return null
        if (windows().any { other ->
                other.id != win.id && other.layer >= win.layer && !ControlBorderWindow.paintOnly(other) &&
                    if (Build.VERSION.SDK_INT >= 30) {
                    Region().also(other::getRegionInScreen).contains(x, y)
                } else {
                    Rect().also(other::getBoundsInScreen).contains(x, y)
                }
            }) return null
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return GestureDescription.Builder().apply {
            if (Build.VERSION.SDK_INT >= 30) setDisplayId(live.frame.boundDisplay)
        }.addStroke(GestureDescription.StrokeDescription(path, 0, 65)).build()
    }

    private suspend fun tap(
        live: Live, proposal: PlanProposal, deadline: Long, handoff: () -> Unit, route: (String) -> Unit,
        refOverride: String? = null,
    ): Boolean {
        val ref = refOverride ?: proposal.targetRef
        val frame = live.frame
        val control = frame.target(ref)
        val reversible = control.reversibleControl
        var accepted = false
        fun currentFrame(): Live? {
            val next = try { inspect() } catch (e: PlanHalt) {
                if (e.reason in setOf("WINDOW_TRANSITION", "WINDOW_UNCERTAIN", "SCREEN_CHANGED", "NO_WINDOW")) return null
                throw e
            }
            return next.takeIf { frame.same(it.frame) && SystemClock.elapsedRealtime() < deadline }
        }
        suspend fun unchangedAfterAttempt(ack: Boolean): Live? {
            if (ack && !reversible) return null
            // A return value by itself cannot prove that nothing happened.
            delay(if (ack) 750L else 320L)
            return currentFrame()
        }
        fun issueNative(candidate: Row, bound: Live, name: String): Boolean {
            checkLease()
            if (ScreenAccessibility.windowGeneration() != bound.frame.generation ||
                SystemClock.elapsedRealtime() >= deadline) return false
            handoff()
            route(name)
            return candidate.node.performAction(AccessibilityNodeInfo.ACTION_CLICK).also { accepted ->
                if (accepted && displayId == Display.DEFAULT_DISPLAY) com.wangzan101.mika.capsule.ControlBorder.ripple(candidate.node)
            }
        }
        val target = requireNotNull(live.taps[ref])
        var next = live
        if (proposal.exactNavigation) {
            // inspect() rebuilt this frame, including duplicate count and owner,
            // immediately before dispatch. Never fall back to a child or gesture.
            val owner = clickableParent(target)
            planRequire(owner != null && owner.path == control.navigationOwner &&
                V2Burst.exactRow(frame, control, goal), "STALE_FRAME", "导航行已变化，重新识别当前页面。")
            val parent = requireNotNull(owner)
            val actual = control.copy(actionLabel = listOf(control.actionLabel,
                parent.node.viewIdResourceName.orEmpty(), parent.labels.joinToString(" ")).joinToString(" "))
            planRequire(!PlanPrivacy.guard(goal, actual, null), "NO_ACTION_SUPPORT", "导航控件已改变。")
            return issueNative(parent, live, "parent")
        }
        if (clickableRow(target, target)) {
            accepted = issueNative(target, live, "node")
            if (proposal.inBurst) return accepted
            next = unchangedAfterAttempt(accepted) ?: return accepted
        }
        val freshTarget = next.taps[ref] ?: return accepted
        val parent = clickableParent(freshTarget)
        if (parent != null) {
            val actual = control.copy(actionLabel = listOf(control.actionLabel,
                parent.node.viewIdResourceName.orEmpty(), parent.labels.joinToString(" ")).joinToString(" "))
            val mutating = PlanPrivacy.guard(goal, actual, null)
            if (proposal.inBurst) {
                planRequire(!mutating && PlanPrivacy.navigationTap(actual), "NO_ACTION_SUPPORT", "导航控件已改变。")
                return issueNative(parent, next, "parent")
            }
            val parentAck = issueNative(parent, next, "parent")
            accepted = accepted || parentAck
            next = unchangedAfterAttempt(parentAck) ?: return accepted
        }
        // Never escalate a learned navigation step to a coordinate gesture.
        planRequire(!proposal.inBurst, "NO_ACTION_SUPPORT", "未找到可确定执行的导航控件。")
        val fresh = next
        val exact = fresh.taps[ref] ?: return accepted
        val displayMetrics = secondary?.metrics() ?: service.resources.displayMetrics
        val bounds = Rect().also(exact.node::getBoundsInScreen)
        val (tx, ty) = AntiBanController.jitterPoint(bounds, SafetyPreferences.current().antiBanEnabled)
        val shellHelper = app.phone.hub.shell.value
        val gameOrCanvas = fresh.frame.items.size <= 3 || fresh.frame.region != null
        val landscape = displayMetrics.widthPixels > displayMetrics.heightPixels
        val pressMs = com.wangzan101.mika.cap.phone.a11y.TouchRoutePolicy.effectivePressMs(
            com.wangzan101.mika.cap.phone.a11y.TouchRoutePolicy.MIN_GAME_PRESS_MS, landscape, gameOrCanvas)
        val preferShell = com.wangzan101.mika.cap.phone.a11y.TouchRoutePolicy.shouldPreferShellTouch(
            displayId = fresh.frame.boundDisplay,
            shellAlive = V33PlanGesture.isShellAlive(shellHelper),
            carefulApp = false,
            screenWidth = displayMetrics.widthPixels,
            screenHeight = displayMetrics.heightPixels,
            hasGameOrCanvasSurface = gameOrCanvas,
        )
        if (preferShell && bounds.width() >= 4 && bounds.height() >= 4 &&
            tx in 0 until displayMetrics.widthPixels && ty in 0 until displayMetrics.heightPixels &&
            fresh.blockedBounds.none { it.contains(tx, ty) }) {
            checkLease()
            if (ScreenAccessibility.windowGeneration() == fresh.frame.generation && SystemClock.elapsedRealtime() < deadline) {
                handoff()
                if (V33PlanGesture.injectShellSingleStroke(shellHelper, fresh.frame.boundDisplay, listOf(tx to ty), pressMs)) {
                    route("shell_gesture")
                    if (displayId == Display.DEFAULT_DISPLAY) com.wangzan101.mika.capsule.ControlBorder.ripple(tx, ty)
                    return true
                }
            }
        }
        val touch = withContext(Dispatchers.Main.immediate) {
            currentCoroutineContext().ensureActive()
            val gesture = gestureFor(fresh, exact) ?: return@withContext false
            withTimeoutOrNull(1_400) {
                suspendCancellableCoroutine<Boolean> { waiting ->
                    checkLease()
                    if (ScreenAccessibility.windowGeneration() != fresh.frame.generation ||
                        SystemClock.elapsedRealtime() >= deadline) {
                        waiting.resume(false)
                    } else {
                        handoff()
                        route("gesture")
                        val callback = object : AccessibilityService.GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription) {
                                if (waiting.isActive) waiting.resume(true)
                            }

                            override fun onCancelled(gestureDescription: GestureDescription) {
                                if (waiting.isActive) waiting.resume(false)
                            }
                        }
                        if (service.dispatchGesture(gesture, callback, null)) {
                            if (displayId == Display.DEFAULT_DISPLAY) com.wangzan101.mika.capsule.ControlBorder.ripple(exact.node)
                        } else if (waiting.isActive) waiting.resume(false)
                    }
                }
            } ?: true // No callback does not justify sending another touch.
        }
        return accepted || touch
    }

    /** No global paste gestures, saved clipboard copies, custom IME, or blind replay.
     * Rebind after focus/IME animation. A custom field may receive a short-lived, sensitive
     * clip only if it is still empty, visible, safe and owns focus in the original window. */
    private suspend fun typeText(
        live: Live, proposal: PlanProposal, args: Bundle, expires: Long, handoff: () -> Unit, route: (String) -> Unit,
        refOverride: String? = null,
    ): Boolean {
        val ref = refOverride ?: proposal.targetRef
        val initial = live.frame.target(ref)
        val first = requireNotNull(live.nodes[ref])
        fun allowed(view: Live): Boolean {
            checkLease()
            return view.frame.generation == ScreenAccessibility.windowGeneration() &&
                SystemClock.elapsedRealtime() < expires
        }
        fun field(view: Live): AccessibilityNodeInfo? {
            if (!allowed(view) || view.frame.pkg != live.frame.pkg || view.frame.window != live.frame.window) return null
            val item = view.frame.items.singleOrNull {
                it.editable && it.resource == initial.resource && it.path == initial.path &&
                    it.role == initial.role && it.hint == initial.hint && it.text.isBlank()
            } ?: return null
            PlanPrivacy.guard(goal, item, proposal.text)
            return view.nodes[item.ref]?.takeIf { it.isEditable && !it.isPassword && it.isEnabled && it.isVisibleToUser }
        }
        if (first.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT } && allowed(live)) {
            handoff()
            route("set_text")
            if (first.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true
            delay(250)
        }
        if (initial.text.isNotBlank() || proposal.text.isBlank() || Build.VERSION.SDK_INT < 28) return false
        val current = inspect()
        val native = field(current) ?: return false
        if (!native.isFocused) {
            handoff()
            route("focus")
            if (!native.performAction(AccessibilityNodeInfo.ACTION_FOCUS) && native.isClickable && allowed(current)) {
                handoff()
                native.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            delay(420)
        }
        val focused = inspect()
        val target = field(focused)?.takeIf { it.isFocused } ?: return false
        // An input connection is commonly installed only after focus. Prefer the field API.
        if (!first.isFocused && target.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }) {
            handoff()
            route("focused_set_text")
            if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true
            delay(250)
        }
        val refreshed = inspect()
        val bound = field(refreshed)?.takeIf { it.isFocused } ?: return false
        if (com.wangzan101.mika.DevPrivacyFence.protectedNode(bound) ||
            com.wangzan101.mika.DevPrivacyFence.unsafeInput(proposal.text, bound)) return false
        // The system clipboard is global; the side task must not borrow the owner's clipboard.
        if (displayId != Display.DEFAULT_DISPLAY) return false
        val clipboard = app.getSystemService(ClipboardManager::class.java) ?: return false
        val mark = "mika:" + newPlanId()
        var borrowed = false
        var previousClip: ClipData? = null
        return try {
            // Locally snapshot and restore any previous clipboard content without logging
            // or sending it to the cloud, so normal paste input works even when clipboard is non-empty.
            val pasted = app.capsule.withPasteIndicator(cleaning = false) {
                checkLease()
                fun sameEditor() = bound.refresh() && bound.isFocused && bound.isEditable && bound.isEnabled &&
                    bound.isVisibleToUser && !bound.isPassword && bound.windowId == live.frame.window &&
                    bound.packageName?.toString() == live.frame.pkg && (bound.isShowingHintText || bound.text.isNullOrBlank()) &&
                    !com.wangzan101.mika.DevPrivacyFence.protectedNode(bound) &&
                    SystemClock.elapsedRealtime() < expires
                if (!sameEditor()) false else {
                    previousClip = if (clipboard.hasPrimaryClip()) runCatching { clipboard.primaryClip }.getOrNull() else null
                    val clip = ClipData.newPlainText(mark, proposal.text)
                    clip.description.extras = PersistableBundle().apply {
                        putBoolean("android.content.extra.IS_SENSITIVE", true)
                    }
                    handoff()
                    clipboard.setPrimaryClip(clip)
                    borrowed = true
                    if (clipboard.primaryClipDescription?.label != mark || !sameEditor()) false else {
                        checkLease()
                        handoff()
                        route("focused_paste")
                        bound.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                    }
                }
            }
            if (borrowed) delay(220)
            pasted
        } catch (_: SecurityException) { false }
        finally {
            if (borrowed) withContext(NonCancellable) {
                runCatching {
                    app.capsule.withPasteIndicator(cleaning = true) {
                        if (clipboard.primaryClipDescription?.label == mark) {
                            val prior = previousClip
                            if (prior != null) clipboard.setPrimaryClip(prior) else clipboard.clearPrimaryClip()
                        }
                        true
                    }
                }
            }
        }
    }

    /** Each witness was captured only after PlanApplications.bind checked the
     * current package, version and signer. A fresh scope is never retrofitted
     * onto the old frame; a missing or ambiguous proof means replan. */
    private fun reboundTarget(native: PlanFrame, live: PlanFrame, proposal: PlanProposal): PlanControl? {
        val current = live.nativeTaps ?: return null
        val matched = native.nativeTaps?.rebind(proposal.targetRef, current) ?: return null
        if (!PlanPrivacy.safeLabel(matched.text, 160) || PlanPrivacy.protected(matched.text)) return null
        PlanPrivacy.guard(goal, matched, null)
        return matched
    }

    suspend fun act(frame: PlanFrame, proposal: PlanProposal, expires: Long,
                    reserve: () -> Unit, handoff: () -> Unit, route: (String) -> Unit) =
        withContext(Dispatchers.IO) { withNodes {
            planRequire(frame.boundDisplay == displayId, "STALE_FRAME", "任务已切换屏幕，未使用原屏幕的操作。")
            val intent = if (proposal.type == "open_app") {
                val dest = targets.singleOrNull { it.pkg == proposal.packageName }
                    ?: throw PlanHalt("APP_NOT_REQUESTED", "已阻止打开任务以外的应用。", "REJECTED")
                if (PlanPrivacy.prohibits(goal, dest.label) || PlanPrivacy.prohibits(goal, dest.pkg))
                    throw PlanHalt("USER_PROHIBITION", "已阻止打开你明确禁止的应用。", "HELD")
                planRequire(PlanApplications.bind(app, dest.pkg, dest.label) == dest,
                    "APP_CHANGED", "目标应用已变化，未执行。")
                dest.launchIntent()
            } else null
            currentCoroutineContext().ensureActive()
            val native = frame.nativeSource ?: frame
            val exactRead = proposal.type == "tap" && frame.region == null && frame.nativeSource == null &&
                frame.visualEligible && frame.foreground == null && targets.any { it.pkg == frame.pkg } &&
                frame.items.singleOrNull { it.ref == proposal.targetRef }?.let {
                    V2Burst.exactRow(frame, it, goal)
                } == true
            var live = if (!exactRead) inspect(visualRead = frame.region != null) else settleNavigationRead(expires,
                now = SystemClock::elapsedRealtime, pause = { delay(it) }) { recheck ->
                currentCoroutineContext().ensureActive()
                checkLease()
                inspect(read = NavigationRead(frame, proposal.targetRef, recheck))
            }
            // High-churn lists: rebind the planned target by stable identity on a fresh frame
            // instead of dropping the step. Cloud-tunable switch and bounded retry count.
            val rebindOn = app.cloud.state.value.device?.rebindEnabled ?: true
            val rebindTries = (app.cloud.state.value.device?.rebindLimit ?: 1).coerceIn(1, 4)
            var frameDrift = !native.same(live.frame)
            var rebound = false
            var reboundControl: PlanControl? = null
            if (frameDrift && rebindOn && !exactRead && proposal.type == "tap" && frame.region == null) {
                var attempt = 0
                while (frameDrift && attempt < rebindTries) {
                    attempt++
                    val matched = if (live.frame.pkg == native.pkg && live.frame.window == native.window)
                        reboundTarget(native, live.frame, proposal) else null
                    if (matched != null) {
                        rebound = true; frameDrift = false; reboundControl = matched
                    } else if (attempt < rebindTries) {
                        live = inspect(visualRead = false)
                        frameDrift = !native.same(live.frame)
                    }
                }
            }
            // v4.4 C04-1: dispatch on the freshly rebound node, never the stale ordinal ref.
            val dispatchRef = reboundControl?.ref ?: proposal.targetRef
            if (rebound && BuildConfig.APPLICATION_ID.endsWith(".dev"))
                android.util.Log.i("MikaPlanV2", "stale_rebind=OK")
            planRequire(!frameDrift || rebound, "STALE_FRAME", "规划时页面已变化，本次动作未执行。")
            if (frame.region != null && proposal.type in setOf("tap", "double_tap", "long_press", "swipe")) {
                val source = frame.foreground ?: targets.singleOrNull { it.pkg == frame.pkg }
                return@withNodes observe(frame, force = true, wantImage = false, rebind = true).use { currentFrame ->
                    currentCoroutineContext().ensureActive()
                    reserve()
                    val bound = inspect(visualRead = true)
                    planRequire(native.same(bound.frame), "STALE_FRAME", "执行前页面已变化。")
                    withContext(Dispatchers.Main.immediate) {
                        V33PlanGesture.issue(service, currentFrame.frame, proposal, goal,
                            preflight = { area, x, y ->
                                if (proposal.targetRef.isNotBlank()) visualPreflight(bound, currentFrame, proposal, expires, area, x, y)
                                else requireVisualCurrent(currentFrame)
                            },
                            handoff = {
                                handoff()
                                if (proposal.type == "tap" && proposal.targetRef.isNotBlank())
                                    remember(source, frame.target(proposal.targetRef).text)
                                else remember(null)
                            }, route = route, shell = app.phone.hub.shell.value)
                    }
                }
            }
            if (frame.region != null) {
                // Targetless back/home/open_app/drag/multi_touch actions still belong to this same visual page.
                observe(frame, force = true, wantImage = false, rebind = true).use { requireVisualCurrent(it) }
            }
            val node = live.nodes[dispatchRef]
            val input = if (proposal.type == "input_text") Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, proposal.text)
            } else null
            val action = when (proposal.type) {
                "tap", "double_tap", "long_press", "drag", "multi_touch", "home" -> null
                "input_text" -> AccessibilityNodeInfo.ACTION_SET_TEXT
                "scroll" -> if (proposal.direction == "down") AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                else -> null
            }
            if (proposal.type == "tap" && proposal.targetRef.isNotBlank() && !live.taps.containsKey(dispatchRef) && node == null)
                planRequire(false, "NO_ACTION_SUPPORT", "当前控件不可见。")
            if (action != null) {
                planRequire(node != null && node.windowId == frame.window && node.isVisibleToUser && node.isEnabled &&
                    (SafetyPreferences.current().allowS1 || !node.isPassword) && node.packageName?.toString() == frame.pkg &&
                    (input != null && node.isEditable || node.actionList.any { it.id == action }), "NO_ACTION_SUPPORT", "当前控件不支持需要的操作。")
            }
            currentCoroutineContext().ensureActive()
            checkLease()
            planRequire(ScreenAccessibility.windowGeneration() == live.frame.generation &&
                SystemClock.elapsedRealtime() < expires, "EXPIRED_FRAME", "这一操作已过期，未执行。")
            if (intent != null) {
                val dest = targets.single { it.pkg == proposal.packageName }
                if (secondary?.launch(dest, live.frame, proposal, expires) {
                        currentCoroutineContext().ensureActive()
                        checkLease()
                        val rebound = inspect()
                        planRequire(native.same(rebound.frame) &&
                            ScreenAccessibility.windowGeneration() == rebound.frame.generation &&
                            SystemClock.elapsedRealtime() < expires, "STALE_FRAME", "启动副屏前画面已变化。")
                        handoff()
                        remember(dest)
                    } == true) return@withNodes true
                return@withNodes withContext(Dispatchers.Main.immediate) {
                    checkLease()
                    planRequire(ScreenAccessibility.windowGeneration() == live.frame.generation &&
                        SystemClock.elapsedRealtime() < expires, "EXPIRED_FRAME", "启动时页面已变化。")
                    handoff()
                    remember(targets.single { it.pkg == proposal.packageName })
                    // On Android 16, prefer the actual app activity when it is still visible.
                    if (!app.foreground.launchFromVisibleActivity(intent)) service.startActivity(intent)
                    true
                }
            }
            // Persist the effect marker first, but do not report Android execution until
            // the final post-commit window/STOP check has succeeded.
            reserve()
            currentCoroutineContext().ensureActive()
            checkLease()
            planRequire(ScreenAccessibility.windowGeneration() == live.frame.generation &&
                SystemClock.elapsedRealtime() < expires, "EXPIRED_FRAME", "执行前窗口已变化。")
            secondary?.action()
            val dm = secondary?.metrics() ?: service.resources.displayMetrics
            val fullBounds = frame.region ?: Rect(0, 0, dm.widthPixels, dm.heightPixels)
            val gameOrCanvas = live.frame.items.size <= 3 || frame.region != null
            if (proposal.type in setOf("double_tap", "long_press", "drag", "multi_touch") ||
                (proposal.type == "tap" && (proposal.targetRef.isBlank() || !live.taps.containsKey(dispatchRef)))) {
                val targetBox = node?.let { Rect().also(it::getBoundsInScreen) }
                remember(null)
                return@withNodes V33PlanGesture.issueDirect(
                    service = service,
                    displayId = live.frame.boundDisplay,
                    displayBounds = fullBounds,
                    proposal = proposal,
                    gameOrCanvas = gameOrCanvas,
                    handoff = handoff,
                    route = route,
                    shell = app.phone.hub.shell.value,
                    targetBox = targetBox,
                )
            }
            if (proposal.type == "tap") {
                val source = live.frame.foreground ?: targets.singleOrNull { it.pkg == live.frame.pkg }
                // A fresh ref can be absent in the old frame (or name a different row).
                // Resolve the entry before marking the operation handed to Android.
                val entry = reboundControl ?: live.frame.target(dispatchRef)
                return@withNodes tap(live, proposal, expires, {
                    handoff()
                    remember(source, entry.text)
                }, route, refOverride = entry.ref)
            }
            remember(null)
            if (input != null) return@withNodes typeText(live, proposal, input, expires, handoff, route, refOverride = dispatchRef)
            handoff()
            when {
                action != null -> requireNotNull(node).performAction(action, input).also { accepted ->
                    if (accepted && proposal.type == "scroll" && displayId == Display.DEFAULT_DISPLAY) com.wangzan101.mika.capsule.ControlBorder.ripple(requireNotNull(node))
                }
                proposal.type == "home" -> {
                    route("home")
                    service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                }
                proposal.type == "back" && frame.boundDisplay != Display.DEFAULT_DISPLAY -> secondary?.back(frame.window, frame.boundDisplay) == true
                proposal.type == "back" -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                else -> false
            }
        } }
}
