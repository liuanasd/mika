package com.wangzan101.mika.cap.phone.a11y

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.core.cloud.NativeRecovery
import com.wangzan101.mika.core.cloud.NativeRecovery.Surface
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Main-display adapter for one scoped assignment. No screenshot, raw coordinates, blind back,
 * model-provided rules, raw text reporting, or permissions used to inspect another process.
 */
internal class NativeRecoveryAdapter(
    context: Context,
    private val targetPackage: String,
    private val targetSignerSha256: String,
    private val targetVersionCode: Long,
    private val scopeActive: () -> Boolean,
    reviewed: Set<NativeRecovery.Rule> = emptySet(),
) {
    private val ctx = context.applicationContext
    private val pm = ctx.packageManager
    // Construct only after the task has acquired its exclusive main-display lease.
    private val taskEpoch = GuardedMainDisplay.guardedEpoch()
    private val rules = reviewed.filter { it.signerSha256 == targetSignerSha256 && it.versionCode == targetVersionCode }.toSet()
    private val home by lazy { trustedHome() }
    private val policy by lazy { NativeRecovery(targetPackage, targetSignerSha256, rules, home) }
    private var targetSeenWall: Long? = null
    private var targetSeenInteractions = -1L
    @Volatile private var stopped: String? = null

    sealed interface Outcome {
        data object Clear : Outcome
        data class Stop(val code: String) : Outcome
        data class Dismissed(val resourceId: String) : Outcome
        data object Reopened : Outcome
    }

    private data class Identity(val signer: String, val version: Long, val uid: Int)
    private data class Live(val frame: NativeRecovery.Frame, val node: AccessibilityNodeInfo? = null)
    private fun now() = SystemClock.elapsedRealtime()
    private fun stop(code: String): Outcome.Stop = Outcome.Stop(code).also { stopped = code }
    private fun eligible() = stopped == null && taskEpoch != null && GuardedMainDisplay.guardedEpoch() == taskEpoch && scopeActive() &&
        ctx.getSystemService(PowerManager::class.java)?.isInteractive == true &&
        ctx.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false

    fun isStopped(): Boolean = stopped != null

    suspend fun beforeRead(): Outcome = guarded {
        val first = sample(false) ?: return@guarded stop("RECOVERY_CANNOT_VERIFY_TOP")
        when (first.frame.surface) {
            Surface.NORMAL_TARGET -> {
                if (!policy.seenTarget(first.frame, now())) return@guarded stop("RECOVERY_TARGET_NOT_TRUSTED")
                targetSeenWall = System.currentTimeMillis()
                targetSeenInteractions = ScreenAccessibility.mainInteractionCount()
                Outcome.Clear
            }
            Surface.SAFE_APP_OVERLAY -> {
                if (first.frame.button == null) return@guarded stop("RECOVERY_NO_REVIEWED_RULE")
                delay(250)
                val second = sample(false) ?: return@guarded stop("RECOVERY_TOP_CHANGED")
                val d = policy.dismiss(first.frame, second.frame, now())
                if (d !is NativeRecovery.Decision.Dismiss) return@guarded stop((d as NativeRecovery.Decision.Stop).code)
                // Re-resolve without suspending before ACTION_CLICK. Never try parent or coordinates.
                val last = sample(false) ?: return@guarded stop("RECOVERY_TOP_CHANGED")
                val n = last.node
                currentCoroutineContext().ensureActive()
                if (n == null || !n.refresh() || !eligible() || now() - last.frame.sampledAtMs !in 0L..300L ||
                    last.frame.generation != d.generation || ScreenAccessibility.windowGeneration() != d.generation ||
                    last.frame.windowId != d.windowId || last.frame.button != second.frame.button ||
                    last.frame.surface != Surface.SAFE_APP_OVERLAY || n.windowId != d.windowId ||
                    n.viewIdResourceName != d.resourceId || !validButton(n, second.frame.button!!.exactLabel) ||
                    !scopeActive() || !n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return@guarded stop("RECOVERY_DISMISS_NOT_DELIVERED")
                if (!scopeActive()) return@guarded stop("RECOVERY_INACTIVE_OR_LOCKED")
                Outcome.Dismissed(d.resourceId)
            }
            Surface.UNKNOWN -> {
                // The scoped guard still enforces all permissions, including an exact package
                // launch from Mika/home. Returning Clear here does not authorize any action.
                val pkg = first.frame.foregroundPackage
                if (targetSeenWall == null && (pkg == ctx.packageName || pkg == home?.packageName)) Outcome.Clear
                else if (targetSeenWall != null && pkg == home?.packageName) resumeAfterExit()
                else stop("RECOVERY_UNSUPPORTED_CONTEXT")
            }
            else -> stop(holdCode(first.frame.surface))
        }
    }

    /** Independent Android exit record required. On ordinary devices another UID's recent
     * exit history is generally not accessible; absence is a hard stop, never an inference. */
    suspend fun onConfirmedExit(): Outcome = guarded { resumeAfterExit() }

    private suspend fun resumeAfterExit(): Outcome {
        val seenAt = targetSeenWall ?: return stop("RECOVERY_NO_TARGET_SEEN")
        val count = targetSeenInteractions
        if (count != ScreenAccessibility.mainInteractionCount() || !osConfirmsExit(seenAt))
            return stop("RECOVERY_EXIT_UNPROVEN")
        val a = sample(true) ?: return stop("RECOVERY_CANNOT_VERIFY_HOME")
        delay(250)
        val b = sample(true) ?: return stop("RECOVERY_CANNOT_VERIFY_HOME")
        val d = policy.reopen(a.frame, b.frame, now())
        if (d !is NativeRecovery.Decision.Reopen) return stop((d as NativeRecovery.Decision.Stop).code)
        val component = pm.getLaunchIntentForPackage(targetPackage)?.component?.takeIf { it.packageName == targetPackage }
            ?: return stop("RECOVERY_NO_EXPLICIT_MAIN")
        val activity = pm.getActivityInfo(component, 0)
        val svc = ScreenAccessibility.instance.value ?: return stop("RECOVERY_NO_SERVICE")
        val last = sample(true)?.frame ?: return stop("RECOVERY_HOME_CHANGED")
        currentCoroutineContext().ensureActive()
        if (!eligible() || last.surface != Surface.CLEAN_SYSTEM_HOME_AFTER_CONFIRMED_TARGET_EXIT ||
            last.windowId != d.homeWindowId || last.generation != d.generation || !last.trustedTopWindow ||
            ScreenAccessibility.windowGeneration() != d.generation || ScreenAccessibility.mainInteractionCount() != count ||
            !activity.enabled || !activity.exported || activity.packageName != targetPackage ||
            !osConfirmsExit(seenAt)) return stop("RECOVERY_HOME_CHANGED")
        if (!scopeActive()) return stop("RECOVERY_INACTIVE_OR_LOCKED")
        svc.startActivity(Intent.makeMainActivity(component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        if (!scopeActive()) return stop("RECOVERY_INACTIVE_OR_LOCKED")
        repeat(12) {
            delay(150)
            val f = sample(false)?.frame
            if (f != null && f.surface == Surface.NORMAL_TARGET && f.foregroundPackage == targetPackage && policy.seenTarget(f, now())) {
                targetSeenWall = System.currentTimeMillis()
                targetSeenInteractions = ScreenAccessibility.mainInteractionCount()
                return Outcome.Reopened
            }
            if (f != null && f.surface !in setOf(Surface.UNKNOWN, Surface.NORMAL_TARGET)) return stop(holdCode(f.surface))
        }
        return stop("RECOVERY_REOPEN_NOT_CONFIRMED")
    }

    private suspend inline fun guarded(crossinline block: suspend () -> Outcome): Outcome = withContext(Dispatchers.Main.immediate) {
        stopped?.let { return@withContext Outcome.Stop(it) }
        try {
            if (!eligible()) stop("RECOVERY_INACTIVE_OR_LOCKED") else block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            stop("RECOVERY_CANNOT_VERIFY")
        }
    }

    private fun holdCode(s: Surface) = when (s) {
        Surface.CAPTCHA_OR_RISK_CONTROL -> "RECOVERY_HUMAN_CHALLENGE"
        Surface.LOGIN_OR_PERMISSION -> "RECOVERY_HUMAN_LOGIN_PERMISSION"
        Surface.PAYMENT_OR_ACCOUNT -> "RECOVERY_HUMAN_PAYMENT_ACCOUNT"
        else -> "RECOVERY_PROTECTED"
    }

    @Suppress("DEPRECATION")
    private fun identity(pkg: String): Identity? {
        val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        val cert = info.signingInfo?.apkContentsSigners?.singleOrNull() ?: return null
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.toByteArray()).joinToString("") { "%02x".format(it) }
        return Identity(digest, info.longVersionCode, info.applicationInfo?.uid ?: return null)
    }

    private fun trustedHome(): NativeRecovery.HomeIdentity? = runCatching {
        val info = pm.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo ?: return null
        val pkg = info.packageName
        if (!info.enabled || !info.exported || pkg == "android" || pkg == targetPackage ||
            info.applicationInfo.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0 ||
            pm.checkSignatures(pkg, "android") != PackageManager.SIGNATURE_MATCH) return null
        NativeRecovery.HomeIdentity(pkg, identity(pkg)?.signer ?: return null)
    }.getOrNull()

    private fun osConfirmsExit(since: Long): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        return runCatching {
            val end = System.currentTimeMillis()
            val id = identity(targetPackage) ?: return false
            if (end < since || end - since > 15_000 || id.signer != targetSignerSha256 || id.version != targetVersionCode) return false
            // This is a normal public API, never a shell/DUMP permission grant.
            val info = ctx.getSystemService(ActivityManager::class.java)
                ?.getHistoricalProcessExitReasons(targetPackage, 0, 1)?.singleOrNull() ?: return false
            info.processName == targetPackage && info.realUid == id.uid && info.timestamp in since..end &&
                info.reason in setOf(ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR)
        }.getOrDefault(false)
    }

    private fun sample(confirmedExit: Boolean): Live? {
        val start = now()
        if (!eligible()) return null
        val svc = ScreenAccessibility.instance.value ?: return null
        val g = ScreenAccessibility.windowGeneration()
        val all = svc.windowsOn(Display.DEFAULT_DISPLAY)
        // Inspect only metadata outside scope. Do not traverse the launcher, a notification,
        // another app, or an OS permission dialog to look for 'cancel' or 'close'.
        val w = all.singleOrNull { it.isActive && it.isFocused && it.type == AccessibilityWindowInfo.TYPE_APPLICATION } ?: return null
        val root = w.root ?: return null
        val pkg = root.packageName?.toString() ?: return null
        val signed = identity(targetPackage) ?: return null
        if (signed.signer != targetSignerSha256 || signed.version != targetVersionCode || !root.isVisibleToUser) return null
        val mine = pkg == targetPackage
        val trustedDefaultHome = home?.takeIf { it.packageName == pkg && it == trustedHome() }
        val signer = when {
            mine -> signed.signer
            trustedDefaultHome != null -> trustedDefaultHome.signerSha256
            pkg == ctx.packageName -> identity(pkg)?.signer ?: return null
            else -> ""
        }
        val covered = all.any { other ->
            if (other.id == w.id || other.layer < w.layer) false
            else if (other.isFocused || other.isActive || other.type != AccessibilityWindowInfo.TYPE_SYSTEM) true
            else {
                // System bars may be on a higher layer without covering the app. Never ignore
                // an overlapping permission/IME/overlay window on the strength of its label.
                val a = Rect().also(w::getBoundsInScreen)
                val b = Rect().also(other::getBoundsInScreen)
                a.isEmpty || b.isEmpty || Rect.intersects(a, b)
            }
        }
        var button: NativeRecovery.Button? = null
        var matched: AccessibilityNodeInfo? = null
        val scene: Surface = when {
            covered -> Surface.PROTECTED
            !mine && trustedDefaultHome != null && confirmedExit -> Surface.CLEAN_SYSTEM_HOME_AFTER_CONFIRMED_TARGET_EXIT
            !mine && (trustedDefaultHome != null || pkg == ctx.packageName) -> Surface.UNKNOWN
            !mine -> Surface.PROTECTED
            else -> {
                val inspected = inspect(root, w.id)
                val sensitive = inspected.sensitive
                when {
                    sensitive != null -> sensitive
                    !inspected.complete -> Surface.PROTECTED
                    else -> {
                        val possibilities = rules.mapNotNull { rule -> matchRule(root, w.id, rule)?.let { rule to it } }
                        val pair = possibilities.singleOrNull()
                        if (pair != null) {
                            val rule = pair.first
                            matched = pair.second
                            button = NativeRecovery.Button(pkg, w.id, rule.overlayRootId, rule.resourceId, rule.className, rule.exactLabel, true)
                        }
                        val dialog = inspected.modal || possibilities.isNotEmpty() || all.any {
                            it.id != w.id && it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.root?.packageName?.toString() == targetPackage
                        }
                        if (dialog) Surface.SAFE_APP_OVERLAY else Surface.NORMAL_TARGET
                    }
                }
            }
        }
        if (svc !== ScreenAccessibility.instance.value || !eligible() || g != ScreenAccessibility.windowGeneration()) return null
        return Live(NativeRecovery.Frame(g, w.id, start, pkg, signer, signed.signer, scene, !covered, button, true, signed.version), matched)
    }

    private data class Inspection(val sensitive: Surface?, val modal: Boolean, val complete: Boolean)
    private fun inspect(root: AccessibilityNodeInfo, windowId: Int): Inspection {
        // Inspect only the scoped app. Use transient bounded slices for stop-only classification;
        // neither UI content nor account/verification values are returned, uploaded or logged.
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        val seen = HashSet<AccessibilityNodeInfo>()
        queue.add(root)
        var modal = false
        var visited = 0
        while (queue.isNotEmpty()) {
            if (++visited > MAX_NODES) return Inspection(null, modal, false)
            val n = queue.removeFirst()
            if (!seen.add(n)) continue
            if (!n.isVisibleToUser) continue
            if (n.windowId != windowId || n.packageName?.toString() != targetPackage)
                return Inspection(Surface.PROTECTED, modal, false)
            if (n.isPassword) return Inspection(Surface.LOGIN_OR_PERMISSION, modal, true)
            val cl = n.className?.toString().orEmpty()
            if (cl.contains("WebView", true)) return Inspection(Surface.PROTECTED, modal, true)
            if (cl.contains("Dialog", true) || cl.contains("PopupWindow", true)) modal = true
            for (s in listOf(n.text, n.contentDescription, n.paneTitle, n.viewIdResourceName)) {
                if (s == null) continue
                // Never truncate away hidden risk terms and then authorize an automatic click.
                if (s.length > 768) return Inspection(Surface.PROTECTED, modal, false)
                if (challenge.containsMatchIn(s)) return Inspection(Surface.CAPTCHA_OR_RISK_CONTROL, modal, true)
                if (login.containsMatchIn(s)) return Inspection(Surface.LOGIN_OR_PERMISSION, modal, true)
                if (payment.containsMatchIn(s)) return Inspection(Surface.PAYMENT_OR_ACCOUNT, modal, true)
                // A likely dismiss affordance can only make this LESS permissive: without a
                // reviewed root/control pair, an inline overlay stops instead of gaining a tap.
                if (n.isClickable && s.length <= 16 && s.toString() in likelyOverlayLabels) modal = true
            }
            if (n.childCount > MAX_NODES - visited - queue.size) return Inspection(null, modal, false)
            for (i in 0 until n.childCount) {
                val child = n.getChild(i) ?: return Inspection(null, modal, false)
                queue.add(child)
            }
        }
        return Inspection(null, modal, true)
    }

    private fun matchRule(root: AccessibilityNodeInfo, window: Int, rule: NativeRecovery.Rule): AccessibilityNodeInfo? {
        val overlay = root.findAccessibilityNodeInfosByViewId(rule.overlayRootId).orEmpty()
            .singleOrNull { it.isVisibleToUser && it.windowId == window && it.packageName?.toString() == targetPackage } ?: return null
        val n = root.findAccessibilityNodeInfosByViewId(rule.resourceId).orEmpty()
            .singleOrNull { it.isVisibleToUser && it.windowId == window && it.packageName?.toString() == targetPackage } ?: return null
        if (overlay == n || n.className?.toString() != rule.className || !validButton(n, rule.exactLabel)) return null
        if (overlay.findAccessibilityNodeInfosByViewId(rule.resourceId).orEmpty().singleOrNull { it.isVisibleToUser } != n) return null
        return n
    }

    private fun validButton(n: AccessibilityNodeInfo, label: String): Boolean {
        if (!n.isVisibleToUser || !n.isEnabled || !n.isClickable || n.isLongClickable || n.isEditable ||
            n.isPassword || n.isCheckable || n.isScrollable || n.packageName?.toString() != targetPackage) return false
        val labels = listOfNotNull(n.text, n.contentDescription).filter { it.isNotBlank() }
        return labels.isNotEmpty() && labels.all { it.length <= 24 && it.toString() == label } &&
            n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
    }

    private companion object {
        const val MAX_NODES = 384
        val likelyOverlayLabels = setOf("跳过", "跳过广告", "关闭广告", "稍后再说", "暂不更新", "以后再说", "Skip ad", "Not now")
        val challenge = Regex("captcha|verify you are human|human verification|security verification|verify your identity|slide to verify|access restricted|risk.control|too many requests|人机验证|滑块|安全验证|点选验证|人脸识别|人脸验证|操作频繁|访问频繁|账号异常|账户异常|账号风控|风险校验|行为验证|账户受限|环境异常|验证码", RegexOption.IGNORE_CASE)
        val login = Regex("password|passcode|permissioncontroller|request permission|sign in to continue|log in to continue|登录后继续|请先登录|请登录|扫码登录|一键登录|登录验证|账号登录|手机号登录|请输入密码|隐私授权|需要授权|权限申请|授权访问", RegexOption.IGNORE_CASE)
        val payment = Regex("payment.confirm|confirm payment|enter your pin|付款码|确认付款|立即支付|支付密码|支付确认|转账确认|注销账号|账户安全校验|确认删除|删除后无法恢复", RegexOption.IGNORE_CASE)
    }
}
