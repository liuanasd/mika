package com.wangzan101.mika.core.cloud

/**
 * Task-local authorization for recovery. Not a tool for the model. All inputs come from the
 * native driver, never action arguments, a text/vision model, a cached tree, or a cloud hint.
 * Use one instance for the full lifetime of one active assignment. If that state is lost, do
 * not resume automated recovery for the old assignment. A missing identity/rule means stop.
 *
 * A decision consumes its budget immediately. It is not permission to bypass the ordinary
 * action guard: on the main thread recheck the same top window and generation, target signer,
 * scoped task, and exact live node immediately before acting. Never use coordinates, an
 * ancestor click, KEYCODE_BACK, an implicit Intent, or recovery on an inbound external link.
 */
class NativeRecovery(
    private val targetPackage: String,
    private val targetSignerSha256: String,
    reviewed: Set<Rule> = emptySet(),
    private val homeIdentity: HomeIdentity? = null,
) {
    /** Collected from the system's current HOME resolution and package signatures; no aliases. */
    data class HomeIdentity(val packageName: String, val signerSha256: String)

    /** Only native, separately reviewed resource pairs for this **specific** signed app version.
     * The root must identify a known benign overlay (e.g. a promotional/upgrade nudge), not just
     * an arbitrary layout, and the button must be a descendant. No generic alert 'cancel'.
     */
    data class Rule(
        val overlayRootId: String, val resourceId: String, val className: String, val exactLabel: String,
        val signerSha256: String, val versionCode: Long,
    )

    enum class Surface {
        NORMAL_TARGET, SAFE_APP_OVERLAY,
        /** Requires both independently corroborated involuntary app exit and a clean verified
         * system HOME, not a timeout, a missing node, user navigation, or some other app. */
        CLEAN_SYSTEM_HOME_AFTER_CONFIRMED_TARGET_EXIT,
        CAPTCHA_OR_RISK_CONTROL, LOGIN_OR_PERMISSION, PAYMENT_OR_ACCOUNT, PROTECTED, UNKNOWN,
    }

    /** Construct only for exactly one matching visible, enabled, native ACTION_CLICK node,
     * inside the verified app-owned overlay root. No editable/checkable/long-clickable node,
     * WebView, ambiguous ancestor, non-application or obscured window, or sensitive context.
     */
    data class Button(
        val ownerPackage: String, val windowId: Int, val overlayRootId: String,
        val resourceId: String, val className: String, val exactLabel: String,
        val uniqueVisibleEnabledActionClick: Boolean = false,
    )

    /** sample time is monotonic (Android elapsedRealtime). Independently re-read native
     * ownership, focus, visibility, obscuring windows, package signature and scope on each
     * sample. A protected scene always outranks an apparent overlay or exit. */
    data class Frame(
        val generation: Long, val windowId: Int, val sampledAtMs: Long,
        val foregroundPackage: String, val windowSignerSha256: String, val targetSignerNow: String,
        val surface: Surface, val trustedTopWindow: Boolean = false, val button: Button? = null,
        val taskScopeStillApproved: Boolean = false, val targetVersionCode: Long = 0L,
    )

    sealed interface Decision {
        data class Dismiss(val resourceId: String, val windowId: Int, val generation: Long) : Decision
        data class Reopen(val packageName: String, val homeWindowId: Int, val generation: Long) : Decision
        /** A local reason code only; never expose UI text, account data or model instructions. */
        data class Stop(val code: String) : Decision
    }

    private val allowedRules = reviewed.toSet()
    private val usedResources = mutableSetOf<String>()
    private var issued = 0
    private var reopened = false
    private var lastIssue = -1L
    private var lastTargetSeen = -1L
    private var seenVersion = 0L
    private var latchedStop: String? = null

    /** Never reopen a package merely because it was requested. Must have actually seen its
     * signed foreground window at this installed version during the same assignment. */
    @Synchronized
    fun seenTarget(frame: Frame, nowMs: Long): Boolean {
        if (latchRisk(frame.surface) != null || latchedStop != null || !trusted(frame) ||
            !fresh(frame.sampledAtMs, nowMs) || frame.surface != Surface.NORMAL_TARGET ||
            frame.foregroundPackage != targetPackage || frame.windowSignerSha256 != targetSignerSha256 ||
            frame.sampledAtMs < lastTargetSeen) return false
        lastTargetSeen = frame.sampledAtMs
        seenVersion = frame.targetVersionCode
        return true
    }

    @Synchronized
    fun dismiss(first: Frame, current: Frame, nowMs: Long): Decision {
        preflight(first, current, nowMs)?.let { return Decision.Stop(it) }
        if (current.surface != Surface.SAFE_APP_OVERLAY || current.foregroundPackage != targetPackage ||
            current.windowSignerSha256 != targetSignerSha256) return Decision.Stop("RECOVERY_NOT_APP_OVERLAY")
        val button = current.button ?: return Decision.Stop("RECOVERY_NO_PROVEN_BUTTON")
        if (button != first.button || button.ownerPackage != targetPackage || button.windowId != current.windowId ||
            !button.uniqueVisibleEnabledActionClick || button.className !in buttonClasses ||
            button.exactLabel !in negativeLabels || button.overlayRootId == button.resourceId ||
            !ownedResource(button.overlayRootId) || !ownedResource(button.resourceId))
            return Decision.Stop("RECOVERY_BUTTON_NOT_PROVEN")
        val rule = Rule(button.overlayRootId, button.resourceId, button.className, button.exactLabel,
            targetSignerSha256, current.targetVersionCode)
        if (rule !in allowedRules) return Decision.Stop("RECOVERY_NO_REVIEWED_RULE")
        // IDs rather than a window generation: a new generation cannot defeat the same-screen cap.
        if (!usedResources.add(button.resourceId)) return Decision.Stop("RECOVERY_ALREADY_ATTEMPTED")
        consume(nowMs)
        return Decision.Dismiss(button.resourceId, current.windowId, current.generation)
    }

    @Synchronized
    fun reopen(first: Frame, current: Frame, nowMs: Long): Decision {
        preflight(first, current, nowMs)?.let { return Decision.Stop(it) }
        val home = homeIdentity
        if (current.surface != Surface.CLEAN_SYSTEM_HOME_AFTER_CONFIRMED_TARGET_EXIT || home == null ||
            !pkg.matches(home.packageName) || !sha.matches(home.signerSha256) ||
            home.packageName == targetPackage || current.foregroundPackage != home.packageName ||
            current.windowSignerSha256 != home.signerSha256 || current.button != null || first.button != null)
            return Decision.Stop("RECOVERY_NOT_CONFIRMED_EXIT_TO_HOME")
        if (seenVersion != current.targetVersionCode || lastTargetSeen < 0 || first.sampledAtMs < lastTargetSeen ||
            nowMs - lastTargetSeen > MAX_EXIT_GAP_MS) return Decision.Stop("RECOVERY_NO_RECENT_TARGET")
        if (reopened) return Decision.Stop("RECOVERY_REOPEN_ALREADY_ATTEMPTED")
        reopened = true
        consume(nowMs)
        return Decision.Reopen(targetPackage, current.windowId, current.generation)
    }

    private fun preflight(a: Frame, b: Frame, now: Long): String? {
        // A challenge, permission window, or other protected scene seen on either read latches
        // recovery off for this assignment. A later home/overlay frame cannot paper it over.
        val blocked = latchRisk(a.surface) ?: latchRisk(b.surface) ?: latchedStop
        if (blocked != null) return blocked
        if (!trusted(a) || !trusted(b)) return "RECOVERY_UNTRUSTED_FRAME"
        if (a.generation != b.generation || a.windowId != b.windowId || a.surface != b.surface ||
            a.foregroundPackage != b.foregroundPackage || a.windowSignerSha256 != b.windowSignerSha256 ||
            a.targetVersionCode != b.targetVersionCode ||
            !fresh(b.sampledAtMs, now) || a.sampledAtMs < 0 || b.sampledAtMs < a.sampledAtMs ||
            b.sampledAtMs - a.sampledAtMs !in MIN_STABILITY_MS..MAX_STABILITY_MS)
            return "RECOVERY_STALE_OR_CHANGED_WINDOW"
        if (issued >= MAX_ISSUED) return "RECOVERY_TASK_LIMIT"
        if (lastIssue >= 0 && (now < lastIssue || now - lastIssue < FIXED_BACKOFF_MS))
            return "RECOVERY_RATE_LIMITED"
        return null
    }

    private fun latchRisk(surface: Surface): String? {
        val code = when (surface) {
            Surface.CAPTCHA_OR_RISK_CONTROL -> "RECOVERY_HUMAN_CHALLENGE"
            Surface.LOGIN_OR_PERMISSION -> "RECOVERY_HUMAN_LOGIN_PERMISSION"
            Surface.PAYMENT_OR_ACCOUNT -> "RECOVERY_HUMAN_PAYMENT_ACCOUNT"
            Surface.PROTECTED -> "RECOVERY_PROTECTED"
            else -> null
        }
        if (code != null && latchedStop == null) latchedStop = code
        return latchedStop
    }

    private fun trusted(f: Frame): Boolean = f.trustedTopWindow && f.taskScopeStillApproved &&
        f.windowId >= 0 && f.generation >= 0 && f.targetVersionCode > 0 &&
        pkg.matches(targetPackage) && pkg.matches(f.foregroundPackage) &&
        sha.matches(targetSignerSha256) && f.targetSignerNow == targetSignerSha256 &&
        sha.matches(f.windowSignerSha256)

    private fun fresh(t: Long, now: Long): Boolean = t >= 0 && now >= t && now - t <= MAX_AGE_MS
    private fun ownedResource(id: String): Boolean = id.startsWith("$targetPackage:id/") &&
        name.matches(id.substringAfter(":id/"))
    private fun consume(nowMs: Long) { issued++; lastIssue = nowMs }

    private companion object {
        val pkg = Regex("[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z][a-zA-Z0-9_]*)+")
        val sha = Regex("[0-9a-f]{64}")
        val name = Regex("[a-zA-Z][a-zA-Z0-9_]{0,95}")
        val buttonClasses = setOf("android.widget.Button", "android.widget.ImageButton")
        val negativeLabels = setOf("关闭", "跳过", "稍后再说", "暂不更新", "Close", "Skip", "Not now", "Later")
        const val MIN_STABILITY_MS = 200L
        const val MAX_STABILITY_MS = 1500L
        const val MAX_AGE_MS = 300L
        const val MAX_EXIT_GAP_MS = 15000L
        const val FIXED_BACKOFF_MS = 3000L
        const val MAX_ISSUED = 2
    }
}
