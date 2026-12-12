package com.wangzan101.mika.cap.phone.a11y

import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.agent.AppIntentRouter
import com.wangzan101.mika.core.cloud.CloudIntentLanding
import com.wangzan101.mika.core.cloud.GeneralExploreBoundary
import com.wangzan101.mika.core.cloud.CloudIntentWindow
import com.wangzan101.mika.core.device.access.AppAccessDenied
import com.wangzan101.mika.core.device.access.AppAccessPolicy
import com.wangzan101.mika.core.safety.gate.SensitiveActionRules
import com.wangzan101.mika.core.screen.uistate.ActionResult
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import android.graphics.Rect
import com.wangzan101.mika.cloud.CloudStopFence.Movement
import com.wangzan101.mika.core.cloud.CloudScreenStop
import com.wangzan101.mika.core.cloud.CloudWorkflow
import com.wangzan101.mika.core.cloud.WorkflowVerifier
import com.wangzan101.mika.core.screen.uistate.UiElement
import com.wangzan101.mika.core.screen.uistate.normalize
import java.security.MessageDigest

/**
 * Explicitly legacy, main-display, platform Settings only. No native source authority
 * for scoped/V2, no shell, raw gestures, generic clicks, IME, pixels or third-party reads.
 * Reserving a movement is distinct from observing a page and from proving a task result.
 */
internal class CloudPhoneScreen(
    private val context: Context,
    private val workflow: CloudWorkflow,
    override val appAccess: AppAccessPolicy,
    private val claimCurrent: () -> Boolean,
    private val movementCurrent: () -> Boolean,
    private val movement: suspend (Movement, suspend () -> ActionResult) -> ActionResult,
) : ScreenPort {
    override val screenMode = "main"
    private val service get() = ScreenAccessibility.instance.value
    private val observedSettings = workflow.observedV2
    private val completionIds = workflow.completion.postconditions.requiredResources +
        workflow.completion.checkpoints.map { it.resourceId }
    private val requiredIds = completionIds + workflow.preconditions.requiredResources + workflow.preconditions.loginResources
    private val permittedActions = if (GeneralExploreBoundary.applies(workflow))
        GeneralExploreBoundary.actions(workflow)
    else GeneralExploreBoundary.readActions.intersect(setOf("android.settings.SETTINGS", "android.settings.DEVICE_INFO_SETTINGS"))
    // Separate, transient safety inspection: suppressed labels can veto a read but
    // cannot earn a checkpoint in the run verifier.
    private val localVeto = WorkflowVerifier(workflow)

    /** No framework nodes or arbitrary labels survive a snapshot. */
    private data class Frame(val id: String, val generation: Long, val windowId: Int, val revision: Long,
                             val signature: String, val entries: List<UiElement>,
                             val time: Long = SystemClock.elapsedRealtime())
    private data class Inspection(val frame: Frame, val screen: ScreenSnapshot, val scrollNode: AccessibilityNodeInfo?)
    private var offered: Frame? = null
    private fun requireClaim() {
        if (!claimCurrent()) {
            offered = null
            throw CancellationException("CLOUD_CLAIM_INACTIVE")
        }
    }
    private fun denyLegacyCapture(): Nothing {
        offered = null
        throw AppAccessDenied("app_access_protected", null)
    }

    private fun trustedSettings(): Boolean = runCatching {
        val pm = context.packageManager
        val app = pm.getApplicationInfo(SETTINGS, 0)
        app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0 &&
            pm.checkSignatures(SETTINGS, "android") == PackageManager.SIGNATURE_MATCH
    }.getOrDefault(false)

    private fun allowedPackage(pkg: String?) = pkg == SETTINGS && !workflow.scopedV3 &&
        workflow.scope.allowedPackages == setOf(SETTINGS) && workflow.preconditions.targetPackage == SETTINGS &&
        workflow.completion.postconditions.packageName == SETTINGS && trustedSettings() &&
        appAccess.current().denial(SETTINGS) == null

    private fun homePackage(): String? = context.packageManager.resolveActivity(
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY
    )?.activityInfo?.takeIf { it.enabled && it.exported }?.packageName

    private fun safeOrigin(win: AccessibilityWindowInfo): String {
        val pkg = win.root?.packageName?.toString() ?: denyLegacyCapture()
        if (pkg != context.packageName && !allowedPackage(pkg) && pkg != homePackage()) denyLegacyCapture()
        requireClaim()
        return pkg
    }

    fun foregroundPackage(): String {
        val source = service ?: denyLegacyCapture()
        return safeOrigin(checkedWindow(source, ScreenAccessibility.windowGeneration()))
    }

    private fun checkedWindow(source: ScreenAccessibility, generation: Long): AccessibilityWindowInfo {
        requireClaim()
        val app = context.applicationContext as? MikaApp ?: denyLegacyCapture()
        val lock = context.getSystemService(KeyguardManager::class.java) ?: denyLegacyCapture()
        if (service !== source || app.appAccess.sensitiveUi || app.phone.smsLogin.privateLoginActive ||
            lock.isKeyguardLocked || lock.isDeviceLocked ||
            context.getSystemService(PowerManager::class.java)?.isInteractive != true) denyLegacyCapture()
        val windows = source.windowsOn(Display.DEFAULT_DISPLAY)
        val win = windows.singleOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive && it.isFocused }
            ?: denyLegacyCapture()
        if (windows.any { other -> other.id != win.id && (other.isActive || other.isFocused ||
                other.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                other.layer >= win.layer && (other.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                    other.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY)) }) denyLegacyCapture()
        if (generation != ScreenAccessibility.windowGeneration() || service !== source) denyLegacyCapture()
        return win
    }

    private fun metadata(win: AccessibilityWindowInfo): List<AccessibilityNodeInfo> {
        val nodes = ArrayList<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 64 || nodes.size >= 512 || node.windowId != win.id ||
                node.packageName?.toString() != SETTINGS || node.isPassword || node.isEditable ||
                ScreenReader.canSetText(node) || node.className?.toString()?.contains("WebView", true) != false ||
                PRIVATE_FIELD.containsMatchIn(node.viewIdResourceName.orEmpty())) denyLegacyCapture()
            nodes += node
            for (i in 0 until node.childCount) visit(node.getChild(i) ?: denyLegacyCapture(), depth + 1)
        }
        visit(win.root ?: denyLegacyCapture(), 0)
        return nodes
    }

    private fun validate(source: ScreenAccessibility, generation: Long, revision: Long, windowId: Int) {
        val win = checkedWindow(source, generation)
        if (win.id != windowId || !allowedPackage(win.root?.packageName?.toString()) ||
            revision != appAccess.current().revision) denyLegacyCapture()
        requireClaim()
    }

    /** First inspect only ownership/security metadata. Local risk checks precede any
     * projection. Never call the whole-tree reader, build OCR inputs, or cache text.
     */
    private fun inspect(source: ScreenAccessibility, generation: Long, win: AccessibilityWindowInfo,
                        id: String, width: Int, height: Int): Inspection {
        if (!allowedPackage(win.root?.packageName?.toString()) || width <= 0 || height <= 0) denyLegacyCapture()
        val access = appAccess.current().revision
        val nodes = metadata(win)
        validate(source, generation, access, win.id)
        val visible = nodes.filter { it.isVisibleToUser }
        val counts = visible.groupingBy { it.viewIdResourceName }.eachCount()
        val public = mutableListOf<UiElement>()
        val local = mutableListOf<UiElement>()
        val scrollable = mutableListOf<Pair<UiElement, AccessibilityNodeInfo>>()
        val modelIds = linkedSetOf<String>()
        val structure = MessageDigest.getInstance("SHA-256")
        for (n in visible) {
            requireClaim()
            if (n.windowId != win.id || n.packageName?.toString() != SETTINGS || n.isPassword ||
                n.isEditable || ScreenReader.canSetText(n)) denyLegacyCapture()
            val rid = n.viewIdResourceName
            val cls = n.className?.toString() ?: denyLegacyCapture()
            val box = Rect().also { n.getBoundsInScreen(it) }
            val role = cls.substringAfterLast('.')
            val data = listOf(cls, rid, box.flattenToString(), n.childCount, n.isEnabled, n.isClickable,
                n.isChecked, n.isSelected, n.isScrollable, n.isFocused)
            structure.update(data.joinToString("|", postfix = "\n").toByteArray())
            val text = n.text?.take(181)?.toString().orEmpty()
            val description = n.contentDescription?.take(181)?.toString().orEmpty()
            if (GeneralExploreBoundary.isChallenge(text) || GeneralExploreBoundary.isChallenge(description))
                throw Challenge()
            val element = UiElement("@e${public.size + 1}", role, "", box.centerX(), box.centerY(),
                listOf(normalize(box.left, width), normalize(box.top, height), normalize(box.right, width),
                    normalize(box.bottom, height)), rid, false, false, false, className = cls)
            if (text.isNotBlank() || description.isNotBlank())
                local += element.copy(name = text.ifBlank { description }, placeholder = description, clickable = n.isClickable)
            if (box.width() < 5 || box.height() < 5 || box.left < 0 || box.top < 0 ||
                box.right > width || box.bottom > height || !n.isEnabled || n.isCheckable || n.isShowingHintText) continue
            val destination = if (observedSettings) navigationFor(n) else null
            val scroll = n.isScrollable && !n.isClickable && !n.isLongClickable && role in GENERAL_SCROLL_CONTAINERS &&
                !riskContext(n)
            val unique = rid != null && counts[rid] == 1 && GeneralExploreBoundary.safeResource(rid) &&
                !riskContext(n) && !n.isClickable && !n.isLongClickable && cls == "android.widget.TextView"
            val name = when {
                destination != null -> text.trim()
                unique && rid == MODEL && rid in completionIds && !observedSettings ->
                    text.trim().takeIf { MODEL_TEXT.matches(it) && !LONG_DIGITS.containsMatchIn(it) }
                unique && (observedSettings || rid in requiredIds) -> GeneralExploreBoundary.normalizedScalar(text)
                else -> null
            }
            if (name == null && !scroll) continue
            val shown = element.copy(name = name.orEmpty(), semanticNavigation = destination != null,
                clickable = destination != null, scrollable = scroll,
                resourceId = if (destination != null || name != null) rid else null)
            if (name != null && destination == null && rid != null) modelIds += rid
            public += shown
            if (scroll) scrollable += shown to n
        }
        val localFrame = ScreenSnapshot(id, SETTINGS, local, width, height)
        if (local.isNotEmpty() && !SensitiveActionRules.cloudCaptureAllowed(localFrame)) denyLegacyCapture()
        // Enforce all configured hard stops even for labels later omitted from the projection.
        for (chunk in local.chunked(200)) {
            when (localVeto.inspect(localFrame.copy(elements = chunk))) {
                CloudScreenStop.PAUSE -> throw Challenge()
                null -> Unit
                else -> denyLegacyCapture()
            }
        }
        val displayed = public.sortedByDescending { it.resourceId in requiredIds || it.semanticNavigation }.take(48)
        val projection = ScreenSnapshot(id, SETTINGS, displayed, width, height)
        val signature = if (displayed.isEmpty()) "NO_PUBLIC_LABELS"
            else SensitiveActionRules.signature(projection) ?: denyLegacyCapture()
        structure.update(signature.toByteArray())
        val mark = structure.digest().joinToString("") { "%02x".format(it) }
        val frame = Frame(id, generation, win.id, access, mark, displayed)
        val visibleIds = displayed.mapNotNull { it.resourceId }.toSet()
        val result = projection.copy(
            trustedSettingsFrame = if (observedSettings) "${win.id}:$generation:$mark" else null,
            modelResourceIds = visibleIds.intersect(if (observedSettings) modelIds else completionIds))
        validate(source, generation, access, win.id)
        return Inspection(frame, result, scrollable.singleOrNull()?.takeIf { it.first in displayed }?.second)
    }

    private class Challenge : Exception()
    private fun inspectCurrent(source: ScreenAccessibility, expected: Frame? = null): Inspection {
        val generation = ScreenAccessibility.windowGeneration()
        val win = checkedWindow(source, generation)
        val metrics = context.resources.displayMetrics
        val area = source.overlays()?.area()
        val inspection = inspect(source, generation, win, snapshotId(), area?.width ?: metrics.widthPixels,
            area?.height ?: metrics.heightPixels)
        if (expected != null && (!samePage(expected, inspection.frame) ||
                SystemClock.elapsedRealtime() - expected.time !in 0..30_000)) denyLegacyCapture()
        return inspection
    }

    private fun samePage(a: Frame, b: Frame) = a.generation == b.generation && a.windowId == b.windowId &&
        a.revision == b.revision && a.signature == b.signature && a.entries == b.entries

    override suspend fun snapshot() = read(register = true)
    override suspend fun peek() = read(register = false)
    private suspend fun read(register: Boolean): ScreenSnapshot = withContext(Dispatchers.Main.immediate) {
        val previous = offered
        offered = null
        requireClaim()
        val source = service ?: denyLegacyCapture()
        val pkg = safeOrigin(checkedWindow(source, ScreenAccessibility.windowGeneration()))
        if (pkg != SETTINGS) return@withContext ScreenSnapshot(snapshotId(), pkg, emptyList(), 1, 1, hasWindow = false)
        val current = try { inspectCurrent(source) } catch (_: Challenge) {
            return@withContext ScreenSnapshot(snapshotId(), SETTINGS, emptyList(), 1, 1, protected = true,
                captureError = "GENERAL_HUMAN_CHALLENGE")
        }
        requireClaim()
        offered = if (register) current.frame else previous?.takeIf { samePage(it, current.frame) }
        current.screen
    }

    /** Navigation destinations are native *capabilities*, not tasks, and never invoke ACTION_CLICK.
     * Only the actual platform Settings title node supplies semantics; a model label/coordinate cannot.
     */
    private fun navigationFor(n: AccessibilityNodeInfo): String? {
        if (n.className?.toString() != "android.widget.TextView" || n.childCount != 0 ||
            n.packageName?.toString() != GeneralExploreBoundary.SETTINGS ||
            n.viewIdResourceName !in SETTINGS_MENU_TITLES || n.isEditable || n.isPassword || n.isCheckable ||
            !n.isEnabled || !n.isVisibleToUser || n.isLongClickable || riskContext(n)) return null
        val text = n.text?.toString()?.trim()?.takeIf { it.length in 1..40 } ?: return null
        return NATIVE_DESTINATIONS[text.lowercase(java.util.Locale.ROOT)]?.takeIf { it in permittedActions }
    }

    /** An editable item, switch, prompt, admin, login, payment or unknown class is never an actionable target. */
    private fun riskContext(n: AccessibilityNodeInfo): Boolean {
        var p: AccessibilityNodeInfo? = n
        var depth = 0
        while (p != null && depth++ < 5) {
            if (p.isEditable || p.isPassword || p.isCheckable ||
                RISK_ID.containsMatchIn(p.viewIdResourceName.orEmpty()) ||
                RISK_CLASS.containsMatchIn(p.className?.toString().orEmpty())) return true
            p = p.parent
        }
        return false
    }

    override suspend fun screenshotPng(): ByteArray? = null
    override suspend fun screenshotForExternalModel(expected: ScreenSnapshot): ByteArray? = null
    override suspend fun listApps(): List<Pair<String, String>> = emptyList()
    override suspend fun tapXY(x: Int, y: Int): ActionResult = stale
    override suspend fun typeText(ref: String?, snapshotId: String?, text: String): ActionResult = stale
    override suspend fun clearText(ref: String?, snapshotId: String?): ActionResult = stale
    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): ActionResult = stale
    override suspend fun back(): ActionResult = stale
    override suspend fun pressKey(keyCode: Int): ActionResult = stale

    override suspend fun tapRef(ref: String, snapshotId: String): ActionResult = withContext(Dispatchers.Main.immediate) {
        val offeredPage = offered?.takeIf { observedSettings && it.id == snapshotId } ?: return@withContext stale
        val item = offeredPage.entries.singleOrNull { it.ref == ref && it.semanticNavigation } ?: return@withContext stale
        val action = NATIVE_DESTINATIONS[item.name.lowercase(java.util.Locale.ROOT)] ?: return@withContext stale
        if (offeredPage.entries.count { it.semanticNavigation &&
                NATIVE_DESTINATIONS[it.name.lowercase(java.util.Locale.ROOT)] == action } != 1) return@withContext stale
        // The only operation reachable here is a pinned platform Activity, never ACTION_CLICK.
        val result = openSettings(action, offeredPage)
        if (result is ActionResult.Ok) result.copy(hint = "通过已核验的系统页面入口打开；未执行控件点击。") else result
    }

    override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean): ActionResult =
        withContext(Dispatchers.Main.immediate) {
            if (ref != null || snapshotId != null || !movementCurrent()) return@withContext stale
            val frame = offered ?: return@withContext stale
            val source = service ?: return@withContext stale
            offered = null
            val direction = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            if (inspectCurrent(source, frame).scrollNode == null) return@withContext stale
            movement(if (down) Movement.SCROLL_DOWN else Movement.SCROLL_UP) move@{
                val live = inspectCurrent(source, frame)
                val node = live.scrollNode ?: return@move stale
                if (!node.isScrollable || !node.isEnabled || !node.isVisibleToUser ||
                    node.actionList.none { it.id == direction } || node.windowId != frame.windowId ||
                    node.packageName?.toString() != SETTINGS || node.isCheckable || node.isPassword ||
                    node.isEditable || riskContext(node)) return@move stale
                validate(source, frame.generation, frame.revision, frame.windowId)
                currentCoroutineContext().ensureActive()
                if (!movementCurrent() || !node.performAction(direction)) return@move unavailable
                // ACTION_SCROLL_* returning true is not evidence. Require two independent
                // reads in the same focused window and an actual change to public contents.
                delay(250)
                val after = inspectCurrent(source).frame
                if (frame.windowId != after.windowId || frame.revision != after.revision ||
                    after.entries == frame.entries) return@move unavailable
                delay(180)
                inspectCurrent(source, after)
                ActionResult.Ok(changed = true)
            }
        }

    override suspend fun openApp(packageName: String, cold: Boolean): ActionResult = withContext(Dispatchers.Main.immediate) {
        if (cold || !movementCurrent() || !allowedPackage(packageName)) return@withContext stale
        if (foregroundPackage() == packageName) {
            inspectCurrent(service ?: return@withContext stale)
            return@withContext ActionResult.Ok(changed = false)
        }
        val launcher = context.packageManager.getLaunchIntentForPackage(SETTINGS) ?: return@withContext unavailable
        val component = launcher.component?.takeIf { it.packageName == SETTINGS } ?: return@withContext stale
        val info = context.packageManager.getActivityInfo(component, 0)
        if (!info.enabled || !info.exported || info.packageName != SETTINGS) return@withContext stale
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(component)
        launchSettings(intent, setOfNotNull(info.name, info.targetActivity), Movement.OPEN_SETTINGS, null)
    }

    override suspend fun openLink(action: String?, uri: String?, packageName: String?): ActionResult =
        withContext(Dispatchers.Main.immediate) {
            if (action == null || uri != null || !allowedPackage(packageName)) return@withContext stale
            openSettings(action, null)
        }

    private suspend fun openSettings(action: String, expected: Frame?): ActionResult {
        if (!movementCurrent() || action !in permittedActions || action !in GeneralExploreBoundary.readActions ||
            action !in AppIntentRouter.ALLOWED_ACTIONS || !allowedPackage(SETTINGS)) return stale
        val intent = Intent(action).setPackage(SETTINGS)
        val info = context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
            ?.takeIf { it.packageName == SETTINGS && it.exported && it.enabled } ?: return unavailable
        return launchSettings(intent.setComponent(ComponentName(SETTINGS, info.name)),
            setOfNotNull(info.name, info.targetActivity), Movement.SETTINGS_LINK, expected)
    }

    private suspend fun launchSettings(intent: Intent, targetClasses: Set<String>, kind: Movement, expected: Frame?): ActionResult {
        val source = service ?: return unavailable
        val generation = ScreenAccessibility.windowGeneration()
        val origin = checkedWindow(source, generation)
        val originPackage = safeOrigin(origin)
        if (originPackage != SETTINGS && expected != null) return stale
        val previous = if (originPackage == SETTINGS) inspectCurrent(source, expected).frame else null
        val before = previous?.let { CloudIntentWindow(SETTINGS, it.windowId, it.signature.hashCode()) }
        if (previous != null && (previous.windowId != origin.id || previous.generation != generation)) return stale
        offered = null
        return movement(kind) move@{
            val current = checkedWindow(source, generation)
            if (current.id != origin.id || safeOrigin(current) != originPackage || !allowedPackage(SETTINGS)) return@move stale
            if (previous != null) inspectCurrent(source, previous)
            val landing = CloudIntentLanding(SETTINGS, before)
            val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            if (kind == Movement.SETTINGS_LINK) intent.addFlags(flags) else intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val since = SystemClock.uptimeMillis()
            currentCoroutineContext().ensureActive()
            if (ScreenAccessibility.windowGeneration() != generation || !movementCurrent()) return@move stale
            try { source.startActivity(intent) } catch (_: Exception) { return@move unavailable }
            var settled: Frame? = null
            repeat(16) {
                delay(150)
                if (service !== source || !movementCurrent()) return@move stale
                val currentGeneration = ScreenAccessibility.windowGeneration()
                val focused = checkedWindow(source, currentGeneration)
                if (safeOrigin(focused) != SETTINGS) {
                    settled = null
                    return@repeat
                }
                val frame = inspectCurrent(source).frame
                val event = source.settingsWindow?.takeIf { it.since >= since && it.name in targetClasses &&
                    it.generation > generation && it.generation <= frame.generation }?.window
                val now = CloudIntentWindow(SETTINGS, frame.windowId, frame.signature.hashCode())
                val arrived = landing.confirmed(now, event)
                if (arrived && settled?.let { samePage(it, frame) } == true) {
                    requireClaim()
                    return@move ActionResult.Ok(changed = previous == null || !samePage(previous, frame))
                }
                settled = frame
            }
            ActionResult.Failed("CLOUD_INTENT_DESTINATION_NOT_CONFIRMED")
        }
    }

    override suspend fun waitStable(timeoutMs: Long): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs.coerceIn(0, 3_000)
        do {
            requireClaim()
            if (SystemClock.uptimeMillis() - ScreenAccessibility.lastEventUptimeMs(Display.DEFAULT_DISPLAY) >= 160) return true
            delay(50)
        } while (SystemClock.uptimeMillis() < deadline)
        return false
    }

    private companion object {
        const val SETTINGS = GeneralExploreBoundary.SETTINGS
        const val MODEL = "com.android.settings:id/product_model"
        val MODEL_TEXT = Regex("""[\p{L}0-9 ._()-]{1,48}""")
        val LONG_DIGITS = Regex("""\d{7}""")
        val PRIVATE_FIELD = Regex("password|passcode|credential|payment|wallet|seed_phrase|private_key|otp_input|captcha_input", RegexOption.IGNORE_CASE)
        val SETTINGS_MENU_TITLES = setOf("android:id/title", "com.android.settings:id/title",
            "com.android.settings:id/preference_title", "com.android.settings:id/settings_title")
        val RISK_ID = Regex("password|credential|payment|billing|wallet|account|auth|permission|admin|switch|check_box|dialog|captcha|login|delete|reset", RegexOption.IGNORE_CASE)
        val RISK_CLASS = Regex("EditText|Switch|CheckBox|Toggle|Spinner|SeekBar|ProgressBar|RadioButton|Button|WebView|Dialog", RegexOption.IGNORE_CASE)
        val NATIVE_DESTINATIONS = mapOf("存储" to "android.settings.INTERNAL_STORAGE_SETTINGS", "存储空间" to "android.settings.INTERNAL_STORAGE_SETTINGS",
            "运行内存与存储空间" to "android.settings.INTERNAL_STORAGE_SETTINGS", "storage" to "android.settings.INTERNAL_STORAGE_SETTINGS",
            "关于手机" to "android.settings.DEVICE_INFO_SETTINGS", "关于设备" to "android.settings.DEVICE_INFO_SETTINGS",
            "about phone" to "android.settings.DEVICE_INFO_SETTINGS", "about device" to "android.settings.DEVICE_INFO_SETTINGS",
            "省电模式" to "android.settings.BATTERY_SAVER_SETTINGS", "battery saver" to "android.settings.BATTERY_SAVER_SETTINGS")
        val GENERAL_SCROLL_CONTAINERS = setOf("RecyclerView", "ListView", "ScrollView", "NestedScrollView")
        val stale = ActionResult.Failed("CLOUD_STALE_OR_PROHIBITED_TARGET")
        val unavailable = ActionResult.Failed("CLOUD_ACTION_UNAVAILABLE")
    }
}
