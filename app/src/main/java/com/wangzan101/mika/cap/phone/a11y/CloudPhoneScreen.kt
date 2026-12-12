package com.wangzan101.mika.cap.phone.a11y

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.agent.AppIntentRouter
import com.wangzan101.mika.core.cloud.CloudIntentLanding
import com.wangzan101.mika.core.cloud.GeneralExploreBoundary
import com.wangzan101.mika.core.cloud.ScopedNodeRef
import com.wangzan101.mika.core.cloud.ScopedNodeTarget
import com.wangzan101.mika.core.cloud.CloudIntentWindow
import com.wangzan101.mika.core.device.access.AppAccessDenied
import com.wangzan101.mika.core.device.access.AppAccessPolicy
import com.wangzan101.mika.core.safety.gate.SensitiveActionRules
import com.wangzan101.mika.core.screen.uistate.ActionResult
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Main-screen port for cloud workflows. It uses only Android accessibility and public intents. */
internal class CloudPhoneScreen(
    private val context: Context,
    private val allowed: Set<String>,
    override val appAccess: AppAccessPolicy,
    private val completionPackage: String,
    private val completionResourceIds: Set<String>,
    private val generalSettingsIntents: Set<String>? = null,
    private val observedSettings: Boolean = false,
    private val scopedThirdParty: Boolean = false,
    private val claimCurrent: () -> Boolean = { false },
) : ScreenPort {
    private val jobs = ScopedJobViews(context)
    private val recovery by lazy { NativeRecoveryAdapter(context, GeneralExploreBoundary.JOBS,
        GeneralExploreBoundary.JOBS_SIGNER, ScopedJobViews.VERSION,
        scopeActive = { claimCurrent() && scopedThirdParty && allowed == setOf(GeneralExploreBoundary.JOBS) &&
            appAccess.current().denial(GeneralExploreBoundary.JOBS) == null }) }
    private var sawTarget = false
    private var lastScopedActionMs: Long? = null
    private var scopedActionCount = 0
    /** Fixed, transparent rate ceiling (no randomized interaction, coordinate, or idle gesture). Main thread only. */
    private fun consumeScopedAction(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (scopedActionCount >= 8 || lastScopedActionMs?.let { now - it < 1_000 } == true) return false
        lastScopedActionMs = now
        scopedActionCount++
        return true
    }
    private val service get() = ScreenAccessibility.instance.value
    override val screenMode = "main"
    private data class Frame(val id: String, val generation: Long, val windowId: Int, val read: ScreenRead,
                             val observedAt: Long = SystemClock.elapsedRealtime(),
                             val legacyService: java.lang.ref.WeakReference<ScreenAccessibility>? = null,
                             val legacyAccessRevision: Long? = null)
    @Volatile private var offered: Frame? = null

    private fun requireClaim() {
        if (!claimCurrent()) {
            offered = null
            throw CancellationException("CLOUD_CLAIM_INACTIVE")
        }
    }

    // No lock spans an Android call. A handoff already made to the OS is not undone by STOP.
    private suspend fun <T> whileClaimCurrent(call: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        requireClaim()
        val value = call()
        currentCoroutineContext().ensureActive()
        requireClaim()
        return value
    }

    private fun windows(): List<AccessibilityWindowInfo> {
        requireClaim()
        return service?.windowsOn(Display.DEFAULT_DISPLAY).orEmpty()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.sortedByDescending { it.layer }
    }

    fun foregroundPackage(): String? = windows().firstOrNull()?.root?.packageName?.toString().also { requireClaim() }

    private val general get() = generalSettingsIntents != null
    private val trustedSystemSettings by lazy {
        val pkg = GeneralExploreBoundary.SETTINGS
        runCatching {
            val pm = context.packageManager
            val app = pm.getApplicationInfo(pkg, 0)
            app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0 &&
                pm.checkSignatures(pkg, "android") == PackageManager.SIGNATURE_MATCH
        }.getOrDefault(false)
    }
    private fun actualSettingsWindow(w: AccessibilityWindowInfo): Boolean = trustedSystemSettings &&
        w.type == AccessibilityWindowInfo.TYPE_APPLICATION && w.isActive && w.isFocused &&
        w.root?.packageName?.toString() == GeneralExploreBoundary.SETTINGS &&
        service?.windowsOn(Display.DEFAULT_DISPLAY)?.none { it.id != w.id && it.layer >= w.layer &&
            (it.isFocused || it.isActive) } == true

    private fun allowedPackage(pkg: String?) = pkg != null && pkg != context.packageName && pkg in allowed &&
        (!general || (!scopedThirdParty && pkg == GeneralExploreBoundary.SETTINGS) ||
            (scopedThirdParty && allowed == setOf(GeneralExploreBoundary.JOBS) && pkg == GeneralExploreBoundary.JOBS && jobs.installed())) &&
        (!observedSettings || trustedSystemSettings) && appAccess.current().denial(pkg) == null

    private fun scopedWindow(w: AccessibilityWindowInfo): Boolean = scopedThirdParty &&
        allowedPackage(w.root?.packageName?.toString()) && w.isFocused && w.isActive &&
        w.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
        service?.windowsOn(Display.DEFAULT_DISPLAY)?.none { other ->
            other.id != w.id && other.layer >= w.layer && (other.isFocused || other.isActive ||
                other.type == AccessibilityWindowInfo.TYPE_APPLICATION || other.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                other.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY)
        } == true

    override suspend fun snapshot(): ScreenSnapshot = whileClaimCurrent { read(register = true) }
    override suspend fun peek(): ScreenSnapshot = whileClaimCurrent { read(register = false) }

    // A server package list is not a local disclosure permit. The legacy protocol has
    // no third-party signer or privacy grant; only the platform Settings reader remains.
    private fun denyLegacyCapture(): Nothing {
        offered = null
        throw AppAccessDenied("app_access_protected", null)
    }

    private fun legacyWindow(source: ScreenAccessibility, generation: Long): AccessibilityWindowInfo {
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

    // ScreenReader builds labels and hashes before returning its password flag.
    // Check ownership and field metadata first, without copying text or retaining nodes.
    private fun requireLegacyReadOnlyTree(win: AccessibilityWindowInfo, pkg: String) {
        var remaining = 512
        fun checkNode(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 64 || remaining-- <= 0 || node.windowId != win.id ||
                node.packageName?.toString() != pkg || node.isPassword || ScreenReader.canSetText(node) ||
                node.className?.toString()?.contains("WebView", ignoreCase = true) != false) denyLegacyCapture()
            for (index in 0 until node.childCount) {
                checkNode(node.getChild(index) ?: denyLegacyCapture(), depth + 1)
            }
        }
        checkNode(win.root ?: denyLegacyCapture(), 0)
    }

    private fun readLegacy(register: Boolean): ScreenSnapshot {
        // Revoke even for a failed peek; exceptions and rejected frames must not
        // leave an old native target available to a subsequent action.
        val previous = offered
        offered = null
        val source = service ?: denyLegacyCapture()
        val generation = ScreenAccessibility.windowGeneration()
        val revision = appAccess.current().revision
        val win = legacyWindow(source, generation)
        val pkg = win.root?.packageName?.toString() ?: denyLegacyCapture()
        val area = source.overlays()?.area()
        val width = area?.width ?: context.resources.displayMetrics.widthPixels
        val height = area?.height ?: context.resources.displayMetrics.heightPixels
        val id = snapshotId()
        // An out-of-scope foreground (e.g. the launcher) needs no tree to report scope.
        if (!allowedPackage(pkg)) return ScreenSnapshot(id, pkg, emptyList(), width, height)
        if (pkg != GeneralExploreBoundary.SETTINGS || !trustedSystemSettings ||
            width <= 0 || height <= 0 || generation != ScreenAccessibility.windowGeneration()) denyLegacyCapture()
        requireClaim()
        requireLegacyReadOnlyTree(win, pkg)
        val verified = legacyWindow(source, generation)
        if (verified.id != win.id || verified.root?.packageName?.toString() != pkg ||
            appAccess.current().revision != revision || !allowedPackage(pkg)) denyLegacyCapture()
        requireClaim()
        val result = ScreenReader.read(listOf(verified), width, height)
        requireClaim()
        if (!result.hasAppWindow || result.topPackage != pkg || result.passwordField ||
            result.texts.any(GeneralExploreBoundary::isChallenge) || result.entries.any {
                it.node.windowId != win.id || it.node.packageName?.toString() != pkg ||
                    !it.node.isVisibleToUser || it.node.isPassword || it.element.secret
            }) denyLegacyCapture()
        val elements = result.entries.map { entry ->
            entry.element.copy(resourceId = entry.node.viewIdResourceName, className = entry.node.className?.toString())
        }
        val snapshot = ScreenSnapshot(id, pkg, elements, width, height,
            modelResourceIds = if (register && pkg == completionPackage) completionResourceIds else emptySet())
        if (!SensitiveActionRules.cloudCaptureAllowed(snapshot) || elements.any { it.editable }) denyLegacyCapture()
        val current = legacyWindow(source, generation)
        if (current.id != win.id || current.root?.packageName?.toString() != pkg || !allowedPackage(pkg) ||
            appAccess.current().revision != revision || service !== source ||
            generation != ScreenAccessibility.windowGeneration()) denyLegacyCapture()
        requireClaim()
        offered = if (register) {
            Frame(id, generation, win.id, result, legacyService = java.lang.ref.WeakReference(source),
                legacyAccessRevision = revision)
        } else previous?.takeIf {
            it.legacyService?.get() === source && it.legacyAccessRevision == revision &&
                it.windowId == win.id && it.generation == generation && it.read.hash == result.hash && it.read.topPackage == pkg
        }
        return snapshot
    }

    private suspend fun read(register: Boolean): ScreenSnapshot = withContext(Dispatchers.Main.immediate) {
        if (!general) return@withContext readLegacy(register)
        if (scopedThirdParty) {
            val recoveryState = recovery.beforeRead()
            if (recoveryState is NativeRecoveryAdapter.Outcome.Stop) {
                offered = null
                return@withContext ScreenSnapshot(snapshotId(), foregroundPackage(), emptyList(), 1, 1,
                    protected = true, captureError = recoveryState.code)
            }
            if (recoveryState != NativeRecoveryAdapter.Outcome.Clear) offered = null
        }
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
            return@withContext ScreenSnapshot(id, pkg, emptyList(), width, height,
                hasWindow = win != null && !(scopedThirdParty && !sawTarget))
        }
        requireClaim()
        val result = ScreenReader.read(listOf(win), width, height)
        requireClaim()
        val stable = result.topPackage == pkg && generation == ScreenAccessibility.windowGeneration() &&
            (!observedSettings || actualSettingsWindow(win)) && (!scopedThirdParty || scopedWindow(win))
        if (result.passwordField || result.texts.any(GeneralExploreBoundary::isChallenge)) {
            // Detect challenges locally; neither credential values nor challenge content go in model input.
            offered = null
            return@withContext ScreenSnapshot(id, pkg, emptyList(), width, height, protected = true,
                captureError = if (result.passwordField) "GENERAL_PROTECTED" else "GENERAL_HUMAN_CHALLENGE")
        }
        if (scopedThirdParty && stable) sawTarget = true
        if (register) offered = if (stable) Frame(id, generation, win.id, result) else null
        val resourceCounts = if (observedSettings && stable) result.entries.groupingBy { it.node.viewIdResourceName }.eachCount() else emptyMap()
        val valueIds = mutableSetOf<String>()
        val elements = result.entries.mapNotNull { entry ->
            val n = entry.node
            val idName = n.viewIdResourceName
            val el = entry.element.copy(resourceId = idName, className = n.className?.toString())
            if (scopedThirdParty) {
                if (!stable || n.windowId != win.id || n.packageName?.toString() != pkg || !n.isVisibleToUser ||
                    !n.isEnabled || n.isPassword || n.isEditable || n.isCheckable || el.secret || el.editable) return@mapNotNull null
                val target = jobs.describe(n)
                if (target == null) {
                    if (!n.isScrollable || el.className?.substringAfterLast('.') !in GENERAL_SCROLL_CONTAINERS)
                        return@mapNotNull null
                    el.copy(name = "", role = "list", clickable = false, resourceId = null, placeholder = null)
                } else {
                    if (idName == null) return@mapNotNull null
                    valueIds += idName
                    el.copy(name = target.label, role = target.role, resourceId = idName, clickable = true,
                        editable = false, placeholder = null, semanticNavigation = target.navigation, hint = false)
                }
            } else if (!observedSettings) el else {
                val owned = stable && n.windowId == win.id && n.packageName?.toString() == pkg &&
                    n.isVisibleToUser && n.isEnabled && !n.isEditable && !n.isPassword && !n.isCheckable
                val nav = if (owned) navigationFor(n) else null
                val scalar = if (owned && idName != null && resourceCounts[idName] == 1 &&
                    GeneralExploreBoundary.safeResource(idName) && n.className?.toString() == "android.widget.TextView" &&
                    !n.isClickable && !n.isLongClickable && !el.hint && !el.editable && !el.secret &&
                    !riskContext(n)) GeneralExploreBoundary.normalizedScalar(n.text?.toString().orEmpty()) else null
                if (scalar != null) valueIds += idName!!
                // Never expose arbitrary native UI text or account data, even for a voluntary model read.
                el.copy(name = scalar ?: nav?.let { n.text.toString().trim() }.orEmpty(), placeholder = null,
                    semanticNavigation = nav != null)
            }
        }
        val visible = if (!stable) emptyList() else elements.asSequence()
            .filterNot { it.secret || it.editable }
            .sortedByDescending { it.resourceId in completionResourceIds || (observedSettings && (it.semanticNavigation || it.resourceId in valueIds)) }
            .take(48).map { if (observedSettings || scopedThirdParty) it else it.copy(name = if (it.resourceId in completionResourceIds) it.name.take(96) else "",
                placeholder = null) }.toList()
        ScreenSnapshot(id, pkg, visible, width, height, changedDuringRead = !stable, hasWindow = true,
            unreadableApp = pkg.takeUnless { result.hasAppWindow },
            trustedSettingsFrame = if (observedSettings && stable && result.hasAppWindow) "${win.id}:$generation:${result.hash}" else null,
            scopedNativeFrame = scopedThirdParty && stable && result.hasAppWindow,
            modelResourceIds = (if (observedSettings || scopedThirdParty) valueIds else completionResourceIds).takeIf {
                (register || observedSettings || scopedThirdParty) && stable && result.hasAppWindow && !result.passwordField && pkg == completionPackage
            }.orEmpty())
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
        return NATIVE_DESTINATIONS[text.lowercase(java.util.Locale.ROOT)]?.takeIf { it in generalSettingsIntents.orEmpty() }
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

    // Neither cloud protocol grants release of raw pixels. A readable tree,
    // matching window ID or matching hash does not certify the image content.
    override suspend fun screenshotForExternalModel(expected: ScreenSnapshot): ByteArray? = null

    private fun selected(ref: String?, snapshotId: String?): AccessibilityNodeInfo? {
        val frame = offered ?: return null
        if (snapshotId != null && snapshotId != frame.id || frame.generation != ScreenAccessibility.windowGeneration()) return null
        val win = if (general) {
            windows().firstOrNull()?.takeIf { it.id == frame.windowId } ?: return null
        } else {
            val source = frame.legacyService?.get() ?: denyLegacyCapture()
            if (frame.legacyAccessRevision != appAccess.current().revision) denyLegacyCapture()
            legacyWindow(source, frame.generation).takeIf {
                it.id == frame.windowId && it.root?.packageName?.toString() == frame.read.topPackage
            } ?: denyLegacyCapture()
        }
        if (!allowedPackage(win.root?.packageName?.toString())) return null
        val node = if (ref == null) win.root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) else
            frame.read.entries.firstOrNull { it.element.ref == ref }?.node
        return node?.takeIf { it.refresh() && it.isEnabled && it.isVisibleToUser && it.windowId == win.id }
    }

    private data class LiveScoped(val frame: Frame, val win: AccessibilityWindowInfo, val node: AccessibilityNodeInfo,
        val target: ScopedJobViews.Target)

    /** Read two independently obtained full-tree fingerprints; a moving/recycled row, ref from
     * an earlier offer, different focused window, another signer or stale bounds invalidates it. */
    private fun scopedNode(ref: String, snapshotId: String): LiveScoped? {
        if (recovery.isStopped()) return null
        val f = offered?.takeIf { it.id == snapshotId && SystemClock.elapsedRealtime() - it.observedAt in 0..30_000 &&
            it.generation == ScreenAccessibility.windowGeneration() } ?: return null
        val win = windows().firstOrNull()?.takeIf { it.id == f.windowId && scopedWindow(it) } ?: return null
        val old = f.read.entries.singleOrNull { it.element.ref == ref } ?: return null
        requireClaim()
        val live = ScreenReader.read(listOf(win), context.resources.displayMetrics.widthPixels, context.resources.displayMetrics.heightPixels)
        requireClaim()
        if (live.hash != f.read.hash || live.passwordField || live.texts.any(GeneralExploreBoundary::isChallenge)) return null
        val fresh = live.entries.singleOrNull { it.node == old.node && it.locator == old.locator } ?: return null
        val n = fresh.node
        if (!n.refresh() || !n.isVisibleToUser || !n.isEnabled || n.isEditable || n.isPassword || n.isCheckable ||
            n.windowId != win.id || n.packageName?.toString() != GeneralExploreBoundary.JOBS ||
            n.viewIdResourceName != old.locator.resourceId || !scopedWindow(win) ||
            f.generation != ScreenAccessibility.windowGeneration()) return null
        val target = jobs.describe(n) ?: return null
        return LiveScoped(f, win, n, target)
    }

    suspend fun attestScoped(ref: ScopedNodeRef): ScopedNodeTarget? = withContext(Dispatchers.Main.immediate) {
        if (!scopedThirdParty) return@withContext null
        val live = scopedNode(ref.nativeRef, ref.nativeSnapshotId) ?: return@withContext null
        ScopedNodeTarget(live.node.viewIdResourceName ?: return@withContext null,
            live.target.role, live.target.category, live.target.navigation).also { requireClaim() }
    }

    override suspend fun tapRef(ref: String, snapshotId: String): ActionResult = withContext(Dispatchers.Main.immediate) {
        if (scopedThirdParty) {
            val live = scopedNode(ref, snapshotId) ?: return@withContext stale
            // There is deliberately NO actuator for a send/resume/payment/submit/delete proposal.
            if (!live.target.navigation || live.target.category != null) return@withContext stale
            val row = jobs.jobRow(live.node) ?: return@withContext stale
            if (ScreenReader.hash(listOf(live.win)) != live.frame.read.hash ||
                live.frame.generation != ScreenAccessibility.windowGeneration() || !scopedWindow(live.win) ||
                jobs.jobRow(live.node) != row) return@withContext stale
            offered = null
            if (!consumeScopedAction()) return@withContext ActionResult.Failed("SCOPED_RATE_LIMIT")
            return@withContext result(whileClaimCurrent { row.performAction(AccessibilityNodeInfo.ACTION_CLICK) })
        }
        if (general) {
            if (!observedSettings) return@withContext stale
            val frame = offered?.takeIf { it.id == snapshotId &&
                SystemClock.elapsedRealtime() - it.observedAt in 0..30_000 &&
                it.generation == ScreenAccessibility.windowGeneration() } ?: return@withContext stale
            val win = windows().firstOrNull()?.takeIf { it.id == frame.windowId && actualSettingsWindow(it) } ?: return@withContext stale
            val original = frame.read.entries.singleOrNull { it.element.ref == ref } ?: return@withContext stale
            val oldTitle = original.element.name.trim()
            val target = selected(ref, snapshotId) ?: return@withContext stale
            val action = navigationFor(target) ?: return@withContext stale
            if (oldTitle != target.text?.toString()?.trim() || target.windowId != win.id ||
                original.locator.resourceId != target.viewIdResourceName ||
                frame.read.entries.count { navigationFor(it.node) == action } != 1 ||
                ScreenReader.hash(listOf(win)) != frame.read.hash || frame.generation != ScreenAccessibility.windowGeneration() ||
                !actualSettingsWindow(win)) return@withContext stale
            // Consume the observed capability. An OEM might attach arbitrary effects to its row click;
            // launch the resolved official read-only page instead, never click or perform a raw gesture.
            offered = null
            val opened = openLink(action, null, GeneralExploreBoundary.SETTINGS)
            return@withContext if (opened is ActionResult.Ok) opened.copy(hint = "通过已核验的系统页面入口打开；未执行控件点击。") else opened
        }
        val node = selected(ref, snapshotId) ?: return@withContext stale
        // Do not escalate a child's intent to a different clickable ancestor here.
        result(node.isClickable && whileClaimCurrent { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) })
    }

    override suspend fun tapXY(x: Int, y: Int): ActionResult = stale

    override suspend fun typeText(ref: String?, snapshotId: String?, text: String): ActionResult = withContext(Dispatchers.Main.immediate) {
        if (general) return@withContext stale
        val node = selected(ref, snapshotId) ?: return@withContext stale
        if (!node.isEditable || node.isPassword || text.length > 400) return@withContext stale
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        result(whileClaimCurrent { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) })
    }

    override suspend fun clearText(ref: String?, snapshotId: String?): ActionResult = typeText(ref, snapshotId, "")

    override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean): ActionResult = withContext(Dispatchers.Main.immediate) {
        if (general && (ref != null || snapshotId != null)) return@withContext stale
        if (scopedThirdParty) {
            // BOSS browsing scrolls only the reviewed native results list; no carousel, picker,
            // system dialog or anonymous gesture, irrespective of what a remote model requests.
            val frame = offered ?: return@withContext stale
            val win = windows().firstOrNull()?.takeIf { scopedWindow(it) && it.id == frame.windowId } ?: return@withContext stale
            if (SystemClock.elapsedRealtime() - frame.observedAt !in 0..30_000 ||
                frame.generation != ScreenAccessibility.windowGeneration() || ScreenReader.hash(listOf(win)) != frame.read.hash) return@withContext stale
            val n = win.root?.findAccessibilityNodeInfosByViewId(GeneralExploreBoundary.JOBS + ":id/rv_list")
                ?.singleOrNull { it.isVisibleToUser && it.isEnabled && it.isScrollable &&
                    it.windowId == win.id && it.packageName?.toString() == GeneralExploreBoundary.JOBS &&
                    !it.isCheckable && !it.isEditable && it.className?.toString()?.endsWith("RecyclerView") == true } ?: return@withContext stale
            if (!n.refresh() || !scopedWindow(win) || frame.generation != ScreenAccessibility.windowGeneration()) return@withContext stale
            offered = null
            if (!consumeScopedAction()) return@withContext ActionResult.Failed("SCOPED_RATE_LIMIT")
            return@withContext result(whileClaimCurrent { n.performAction(if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) })
        }
        val target = ref ?: offered?.read?.entries?.firstOrNull { it.element.scrollable }?.element?.ref ?: return@withContext stale
        val node = selected(target, snapshotId) ?: return@withContext stale
        if (general && (node.isEditable || node.isPassword ||
                node.className?.toString()?.substringAfterLast('.') !in GENERAL_SCROLL_CONTAINERS)) return@withContext stale
        result(node.isScrollable && whileClaimCurrent { node.performAction(if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) })
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): ActionResult = withContext(Dispatchers.Main.immediate) {
        if (general) return@withContext stale
        if (!allowedPackage(foregroundPackage())) return@withContext stale
        val path = Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }
        result(whileClaimCurrent { service?.gesture(Display.DEFAULT_DISPLAY, path, durationMs.coerceIn(180, 800)) == true })
    }

    override suspend fun back(): ActionResult = withContext(Dispatchers.Main.immediate) {
        if (general) return@withContext stale
        result(allowedPackage(foregroundPackage()) && whileClaimCurrent { service?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) == true })
    }

    override suspend fun pressKey(keyCode: Int): ActionResult = withContext(Dispatchers.Main.immediate) {
        if (general) return@withContext stale
        if (Build.VERSION.SDK_INT < 30 || keyCode != KeyEvent.KEYCODE_ENTER) return@withContext stale
        val node = selected(null, null)?.takeIf { it.isEditable && !it.isPassword } ?: return@withContext stale
        result(whileClaimCurrent { node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) })
    }

    override suspend fun openApp(packageName: String, cold: Boolean): ActionResult = withContext(Dispatchers.Main.immediate) {
        if (!allowedPackage(packageName) || cold) return@withContext stale
        if (scopedThirdParty && recovery.beforeRead() != NativeRecoveryAdapter.Outcome.Clear) return@withContext stale
        if (foregroundPackage() == packageName) return@withContext ActionResult.Ok(changed = false).also { requireClaim() }
        val launch = context.packageManager.getLaunchIntentForPackage(packageName) ?: return@withContext unavailable
        if (scopedThirdParty && launch.component?.packageName != packageName) return@withContext stale
        if (scopedThirdParty && !consumeScopedAction()) return@withContext ActionResult.Failed("SCOPED_RATE_LIMIT")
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
            val started = whileClaimCurrent {
                runCatching { a11y.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }.isSuccess
            }
            if (!started) return@coroutineScope ActionResult.Failed("CLOUD_INTENT_START_REJECTED")
            repeat(16) {
                delay(150)
                if (!allowedPackage(pkg) || service !== a11y) return@coroutineScope stale
                val current = intentWindow()
                if (landing.confirmed(current, matchedWindow)) {
                    requireClaim()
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
        val open = whileClaimCurrent { runCatching { a11y.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess }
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
            requireClaim()
            if (SystemClock.uptimeMillis() - ScreenAccessibility.lastEventUptimeMs(Display.DEFAULT_DISPLAY) >= 160) return true
            delay(50)
        } while (SystemClock.uptimeMillis() < deadline)
        return false
    }

    override suspend fun listApps(): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        whileClaimCurrent { launchableApps(context.packageManager, context.packageName).filter { allowedPackage(it.first) } }
    }

    private fun result(delivered: Boolean) = if (delivered) ActionResult.Ok() else unavailable

    private companion object {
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
