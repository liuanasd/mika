package com.wangzan101.mika.cap.phone.a11y

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.core.agent.AppIntentRouter
import com.wangzan101.mika.core.cloud.CloudIntentLanding
import com.wangzan101.mika.core.cloud.GeneralExploreBoundary
import com.wangzan101.mika.core.cloud.CloudIntentWindow
import com.wangzan101.mika.core.device.access.AppAccessPolicy
import com.wangzan101.mika.core.screen.uistate.ActionResult
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** Main-screen port for cloud workflows. It uses only Android accessibility and public intents. */
internal class CloudPhoneScreen(
    private val context: Context,
    private val allowed: Set<String>,
    override val appAccess: AppAccessPolicy,
    private val completionPackage: String,
    private val completionResourceIds: Set<String>,
    private val generalSettingsIntents: Set<String>? = null,
) : ScreenPort {
    private val service get() = ScreenAccessibility.instance.value
    override val screenMode = "main"
    private data class Frame(val id: String, val generation: Long, val windowId: Int, val read: ScreenRead)
    @Volatile private var offered: Frame? = null

    private fun windows(): List<AccessibilityWindowInfo> = service?.windowsOn(Display.DEFAULT_DISPLAY).orEmpty()
        .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.sortedByDescending { it.layer }

    fun foregroundPackage(): String? = windows().firstOrNull()?.root?.packageName?.toString()

    private val general get() = generalSettingsIntents != null
    private fun allowedPackage(pkg: String?) = pkg != null && pkg != context.packageName && pkg in allowed &&
        (!general || pkg == GeneralExploreBoundary.SETTINGS) && appAccess.current().denial(pkg) == null

    override suspend fun snapshot(): ScreenSnapshot = read(register = true)
    override suspend fun peek(): ScreenSnapshot = read(register = false)

    private suspend fun read(register: Boolean): ScreenSnapshot = withContext(Dispatchers.Main.immediate) {
        val win = windows().firstOrNull()
        val metrics = context.resources.displayMetrics
        val area = service?.overlays()?.area()
        val width = area?.width ?: metrics.widthPixels
        val height = area?.height ?: metrics.heightPixels
        val generation = ScreenAccessibility.windowGeneration()
        val pkg = win?.root?.packageName?.toString()
        val id = snapshotId()
        if (win == null || !allowedPackage(pkg)) {
            if (register) offered = null
            return@withContext ScreenSnapshot(id, pkg, emptyList(), width, height, hasWindow = win != null)
        }
        val result = ScreenReader.read(listOf(win), width, height)
        val stable = result.topPackage == pkg && generation == ScreenAccessibility.windowGeneration()
        if (general && (result.passwordField || result.texts.any(GeneralExploreBoundary::isChallenge))) {
            // Detect challenges locally; neither credential values nor challenge content go in model input.
            offered = null
            return@withContext ScreenSnapshot(id, pkg, emptyList(), width, height, protected = true,
                captureError = if (result.passwordField) "GENERAL_PROTECTED" else "GENERAL_HUMAN_CHALLENGE")
        }
        if (register) offered = if (stable) Frame(id, generation, win.id, result) else null
        val elements = result.entries.map { entry ->
            entry.element.copy(resourceId = entry.node.viewIdResourceName, className = entry.node.className?.toString())
        }
        // Navigation uses explicit system intents, never labels or coordinates. Only reviewed
        // completion resources can contribute screen text. Keep identifiers for structural receipts.
        val visible = if (!general) elements else if (!stable) emptyList() else elements.asSequence()
            .filterNot { it.secret || it.editable }
            .sortedByDescending { it.resourceId in completionResourceIds }
            .take(48).map { it.copy(name = if (it.resourceId in completionResourceIds) it.name.take(96) else "",
                placeholder = null) }.toList()
        ScreenSnapshot(id, pkg, visible, width, height, changedDuringRead = !stable, hasWindow = true,
            unreadableApp = pkg.takeUnless { result.hasAppWindow },
            modelResourceIds = completionResourceIds.takeIf {
                register && stable && result.hasAppWindow && !result.passwordField && pkg == completionPackage
            }.orEmpty())
    }

    override suspend fun screenshotPng(): ByteArray? = null

    override suspend fun screenshotForExternalModel(expected: ScreenSnapshot): ByteArray? {
        if (general) return null // Also blocks adaptive, implicit and on-demand image paths.
        val frame = offered?.takeIf { it.id == expected.snapshotId && it.generation == ScreenAccessibility.windowGeneration() } ?: return null
        val current = windows().firstOrNull()?.takeIf { it.id == frame.windowId } ?: return null
        if (!allowedPackage(current.root?.packageName?.toString()) || frame.read.passwordField) return null
        val shot = service?.takeBoundWindowScreenshot(current.id) as? ScreenAccessibility.MainShot.Ok ?: return null
        val bitmap = shot.bitmap
        try {
            if (frame.generation != ScreenAccessibility.windowGeneration() ||
                ScreenReader.read(listOf(current), expected.width, expected.height).hash != frame.read.hash) return null
            return withContext(Dispatchers.Default) {
                val scale = (1080.0 / maxOf(bitmap.width, bitmap.height)).coerceAtMost(1.0)
                val scaled = Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1),
                    (bitmap.height * scale).toInt().coerceAtLeast(1), true)
                try {
                    ByteArrayOutputStream().use { out ->
                        if (scaled.compress(Bitmap.CompressFormat.JPEG, 78, out) && out.size() <= 2 * 1024 * 1024) out.toByteArray() else null
                    }
                } finally {
                    if (scaled !== bitmap) scaled.recycle()
                }
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun selected(ref: String?, snapshotId: String?): AccessibilityNodeInfo? {
        val frame = offered ?: return null
        if (snapshotId != null && snapshotId != frame.id || frame.generation != ScreenAccessibility.windowGeneration()) return null
        val win = windows().firstOrNull()?.takeIf { it.id == frame.windowId } ?: return null
        if (!allowedPackage(win.root?.packageName?.toString())) return null
        val node = if (ref == null) win.root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) else
            frame.read.entries.firstOrNull { it.element.ref == ref }?.node
        return node?.takeIf { it.refresh() && it.isEnabled && it.isVisibleToUser && it.windowId == win.id }
    }

    override suspend fun tapRef(ref: String, snapshotId: String): ActionResult = withContext(Dispatchers.Main.immediate) {
        if (general) return@withContext stale
        val node = selected(ref, snapshotId) ?: return@withContext stale
        // Do not escalate a child's intent to a different clickable ancestor here.
        result(node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    override suspend fun tapXY(x: Int, y: Int): ActionResult = stale

    override suspend fun typeText(ref: String?, snapshotId: String?, text: String): ActionResult = withContext(Dispatchers.Main.immediate) {
        if (general) return@withContext stale
        val node = selected(ref, snapshotId) ?: return@withContext stale
        if (!node.isEditable || node.isPassword || text.length > 400) return@withContext stale
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        result(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
    }

    override suspend fun clearText(ref: String?, snapshotId: String?): ActionResult = typeText(ref, snapshotId, "")

    override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean): ActionResult = withContext(Dispatchers.Main.immediate) {
        if (general && (ref != null || snapshotId != null)) return@withContext stale
        val target = ref ?: offered?.read?.entries?.firstOrNull { it.element.scrollable }?.element?.ref ?: return@withContext stale
        val node = selected(target, snapshotId) ?: return@withContext stale
        if (general && (node.isEditable || node.isPassword ||
                node.className?.toString()?.substringAfterLast('.') !in GENERAL_SCROLL_CONTAINERS)) return@withContext stale
        result(node.isScrollable && node.performAction(if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): ActionResult = withContext(Dispatchers.Main.immediate) {
        if (general) return@withContext stale
        if (!allowedPackage(foregroundPackage())) return@withContext stale
        val path = Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }
        result(service?.gesture(Display.DEFAULT_DISPLAY, path, durationMs.coerceIn(180, 800)) == true)
    }

    override suspend fun back(): ActionResult = withContext(Dispatchers.Main.immediate) {
        if (general) return@withContext stale
        result(allowedPackage(foregroundPackage()) && service?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) == true)
    }

    override suspend fun pressKey(keyCode: Int): ActionResult = withContext(Dispatchers.Main.immediate) {
        if (general) return@withContext stale
        if (Build.VERSION.SDK_INT < 30 || keyCode != KeyEvent.KEYCODE_ENTER) return@withContext stale
        val node = selected(null, null)?.takeIf { it.isEditable && !it.isPassword } ?: return@withContext stale
        result(node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id))
    }

    override suspend fun openApp(packageName: String, cold: Boolean): ActionResult = withContext(Dispatchers.Main.immediate) {
        if (!allowedPackage(packageName) || cold) return@withContext stale
        if (foregroundPackage() == packageName) return@withContext ActionResult.Ok(changed = false)
        val launch = context.packageManager.getLaunchIntentForPackage(packageName) ?: return@withContext unavailable
        launch(launch, packageName)
    }

    override suspend fun openLink(action: String?, uri: String?, packageName: String?): ActionResult = withContext(Dispatchers.Main.immediate) {
        if (general && (action !in generalSettingsIntents.orEmpty() || action !in GeneralExploreBoundary.readActions))
            return@withContext stale
        if (action == null || action !in AppIntentRouter.ALLOWED_ACTIONS || !action.startsWith("android.settings.") ||
            uri != null || packageName == null || !allowedPackage(packageName)) return@withContext stale
        val intent = Intent(action).setPackage(packageName)
        val target = context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
            ?.takeIf { it.packageName == packageName && it.exported && it.enabled }
            ?: return@withContext ActionResult.Failed("CLOUD_INTENT_TARGET_UNAVAILABLE")
        launchSettings(
            intent.setComponent(ComponentName(target.packageName, target.name)),
            packageName,
            setOfNotNull(target.name, target.targetActivity),
        )
    }

    private suspend fun launchSettings(intent: Intent, pkg: String, targetClasses: Set<String>): ActionResult = coroutineScope {
        val a11y = service ?: return@coroutineScope unavailable
        val before = intentWindow()
        val landing = CloudIntentLanding(pkg, before)
        val since = SystemClock.uptimeMillis()
        var matchedWindow: Int? = null
        val events = launch(start = CoroutineStart.UNDISPATCHED) {
            a11y.eventsFor(Display.DEFAULT_DISPLAY).collect { event ->
                if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                    event.eventTime >= since && event.packageName?.toString() == pkg &&
                    event.className?.toString() in targetClasses) {
                    matchedWindow = event.windowId
                }
            }
        }
        offered = null
        try {
            // Do not clear the whole task. If the resolved Settings component is already
            // beneath another Settings page, bring that component (not just its task) forward.
            val started = runCatching {
                a11y.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }.isSuccess
            if (!started) return@coroutineScope ActionResult.Failed("CLOUD_INTENT_START_REJECTED")
            repeat(16) {
                delay(150)
                if (!allowedPackage(pkg) || service !== a11y) return@coroutineScope stale
                val current = intentWindow()
                if (landing.confirmed(current, matchedWindow)) {
                    return@coroutineScope ActionResult.Ok(changed = current != before)
                }
            }
            ActionResult.Failed("CLOUD_INTENT_DESTINATION_NOT_CONFIRMED")
        } finally {
            events.cancel()
        }
    }

    // Compare only structural view identifiers in memory. No labels or screen content are recorded.
    private fun intentWindow(): CloudIntentWindow? {
        val win = windows().firstOrNull() ?: return null
        val root = win.root ?: return null
        val pkg = root.packageName?.toString() ?: return null
        if (!allowedPackage(pkg)) return null
        val nodes = ArrayDeque<AccessibilityNodeInfo>()
        nodes.add(root)
        var remaining = 48
        var structure = 1
        while (nodes.isNotEmpty() && remaining-- > 0) {
            val node = nodes.removeFirst()
            structure = 31 * structure + (node.className?.toString()?.hashCode() ?: 0)
            structure = 31 * structure + (node.viewIdResourceName?.hashCode() ?: 0)
            structure = 31 * structure + node.childCount
            repeat(minOf(node.childCount, (48 - nodes.size).coerceAtLeast(0))) { index ->
                node.getChild(index)?.let(nodes::addLast)
            }
        }
        return CloudIntentWindow(pkg, win.id, structure)
    }

    private suspend fun launch(intent: Intent, pkg: String): ActionResult {
        val a11y = service ?: return unavailable
        val open = runCatching { a11y.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
        if (!open) return unavailable
        repeat(12) {
            delay(120)
            if (foregroundPackage() == pkg) return ActionResult.Ok(changed = true)
        }
        return unavailable
    }

    override suspend fun waitStable(timeoutMs: Long): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs.coerceIn(0, 3_000)
        do {
            if (SystemClock.uptimeMillis() - ScreenAccessibility.lastEventUptimeMs(Display.DEFAULT_DISPLAY) >= 160) return true
            delay(50)
        } while (SystemClock.uptimeMillis() < deadline)
        return false
    }

    override suspend fun listApps(): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        launchableApps(context.packageManager, context.packageName).filter { allowedPackage(it.first) }
    }

    private fun result(delivered: Boolean) = if (delivered) ActionResult.Ok() else unavailable

    private companion object {
        val GENERAL_SCROLL_CONTAINERS = setOf("RecyclerView", "ListView", "ScrollView", "NestedScrollView")
        val stale = ActionResult.Failed("CLOUD_STALE_OR_PROHIBITED_TARGET")
        val unavailable = ActionResult.Failed("CLOUD_ACTION_UNAVAILABLE")
    }
}
