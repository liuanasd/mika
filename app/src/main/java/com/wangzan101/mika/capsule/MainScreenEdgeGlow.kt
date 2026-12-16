package com.wangzan101.mika.capsule

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.SweepGradient
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.Display
import android.view.Gravity
import android.view.RoundedCorner
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.RequiresApi
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.cloud.PlanStatus
import com.wangzan101.mika.cloud.DisplayEdgeGlowRegistry
import com.wangzan101.mika.cloud.SecondarySession
import com.wangzan101.mika.ui.components.MotionBudget
import com.wangzan101.mika.ui.components.PacingWorkload
import com.wangzan101.mika.ui.components.WindowVote
import com.wangzan101.mika.ui.components.bindWindowPacing
import com.wangzan101.mika.ui.components.RefreshPolicy
import com.wangzan101.mika.ui.theme.animationsOff
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

private enum class Rim { Running, Guard, Done }

/**
 * The single attached, draw-only accessibility window is the authority for
 * exclusion. A label or package name alone (including ours) is never enough.
 * No input listeners, touch areas, text, images or per-event window updates.
 */
internal object ControlBorder {
    const val TITLE = "Mika.control.rim.v36"
    private const val REQUIRED = LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCHABLE or
        LayoutParams.FLAG_SECURE or LayoutParams.FLAG_LAYOUT_IN_SCREEN
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var view: RimView? = null
    @Volatile var generation = 0L
        private set
    private var owner: String? = null
    private var retired: String? = null
    private var completed: String? = null
    private var captureHidden = false
    // v4.4 C06-1: per-display glow state; secondary tasks never light the main rim.
    private val glowRegistry = DisplayEdgeGlowRegistry()
    internal fun edgeGlowRegistry(): DisplayEdgeGlowRegistry = glowRegistry
    @Volatile private var endedSide = java.lang.ref.WeakReference<PlanStatus>(null)

    /** Synchronous on main, before the helper is allowed to start the side task. */
    internal fun reserveSecondary(displayId: Int): Boolean {
        check(Looper.myLooper() === Looper.getMainLooper())
        val detached = detachedCheck()
        if (!glowRegistry.reserve(displayId)) return false
        hide()
        // A side completion must not inherit the main window's old task id
        // and flash its terminal green animation on display 0.
        owner = null
        if (detached()) return true
        glowRegistry.release(displayId)
        return false
    }

    internal fun registerDisplayGlow(displayId: Int, active: Boolean) {
        glowRegistry.setBoundGlow(displayId, active)
    }

    internal fun releaseSecondary(displayId: Int, previous: PlanStatus? = null) {
        // The engine settles its terminal receipt *after* finish(). Do not
        // render the stale RUNNING snapshot in between, even for a single tick.
        if (previous != null) endedSide = java.lang.ref.WeakReference(previous)
        glowRegistry.release(displayId)
    }

    private fun primaryBlocked() = glowRegistry.secondary.value != null || SecondarySession.active.value
    internal fun releaseAll() { hide(); glowRegistry.clearAll() }
    val visible get() = view?.let { it.isAttachedToWindow && it.visibility == View.VISIBLE } == true

    fun matchesWindow(id: Int): Boolean {
        val current = view ?: return false
        val lp = current.layoutParams as? LayoutParams ?: return false
        return id >= 0 && id != Int.MAX_VALUE && current.verifiedId == id && current.isAttachedToWindow &&
            current.context === ScreenAccessibility.instance.value &&
            current.display?.displayId == Display.DEFAULT_DISPLAY &&
            lp.type == LayoutParams.TYPE_ACCESSIBILITY_OVERLAY && lp.title == TITLE &&
            (lp.flags and REQUIRED) == REQUIRED && !current.isFocusable && !current.isClickable &&
            current === view
    }

    fun setCaptureHidden(hidden: Boolean) {
        check(Looper.myLooper() === Looper.getMainLooper())
        captureHidden = hidden
        view?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
    }

    /** Legacy full-display capture cannot safely sample through FLAG_SECURE.
     * Retire for the remainder of this run, never re-attach between frames. */
    fun retireForLegacyCapture(): Boolean {
        if (Build.VERSION.SDK_INT >= 34) return false
        check(Looper.myLooper() === Looper.getMainLooper())
        retired = owner
        val previous = view ?: return false
        hide()
        return !previous.isAttachedToWindow
    }

    fun observe(app: MikaApp, scope: CoroutineScope, available: Flow<Context?>) {
        val plans = app.cloud.plans
        scope.launch {
            combine(available, plans.progress, plans.selection, MotionBudget.limited, glowRegistry.secondary) {
                    hostCtx, status, selection, limited, secondary ->
                val current = status?.takeIf { selection.mode.permitsDevice && secondary == null &&
                    it.scope == app.cloud.consentScope && !app.phone.smsLogin.privateLoginActive && !app.appAccess.sensitiveUi }
                Triple(hostCtx, current, limited)
            }.collect { (hostCtx, status, limited) ->
                runCatching { render(hostCtx, status, limited) }.onFailure { hide() }
            }
        }
    }

    private fun render(hostCtx: Context?, status: PlanStatus?, limited: Boolean) {
        val style = when {
            status == null -> null
            status.running -> Rim.Running
            status.state == "PAUSED_FOR_HUMAN" && status.resumeAllowed -> Rim.Guard
            status.state == "VERIFIED_DONE" && !status.unresolved && status.taskId == owner -> Rim.Done
            else -> null
        }
        if (hostCtx == null || status == null || style == null || retired == status.taskId ||
            primaryBlocked() || endedSide.get() === status) {
            hide()
            return
        }
        if (completed == status.taskId) return
        if (view?.context !== hostCtx || owner != status.taskId) {
            hide()
            owner = status.taskId
            attach(hostCtx)
        }
        val root = view ?: return
        // Honor the registry: only the display that owns the task may light its rim.
        if (!glowRegistry.isGlowActive(Display.DEFAULT_DISPLAY)) glowRegistry.setGlow(Display.DEFAULT_DISPLAY, true)
        root.update(style, limited || animationsOff(hostCtx))
        if (style == Rim.Done) {
            completed = status.taskId
            main.postDelayed({ if (view === root) hide() }, RefreshPolicy.DONE_MS)
        }
    }

    /** Older local execution does not publish V2 receipts. Reuse the same
     * non-touchable view instead of drawing a second application overlay. */
    fun legacy(show: Boolean, takeover: Boolean) {
        val service = ScreenAccessibility.instance.value
        if (!show || service == null || primaryBlocked()) {
            hide()
            if (retired == "legacy") retired = null
            return
        }
        if (retired == "legacy") return
        runCatching {
            if (view?.context !== service) {
                hide()
                owner = "legacy"
                attach(service)
            }
            view?.update(if (takeover) Rim.Guard else Rim.Running, MotionBudget.limited.value || animationsOff(service))
        }.onFailure { hide() }
    }

    private fun attach(hostCtx: Context) {
        val manager = hostCtx.getSystemService(WindowManager::class.java) ?: return
        val isA11y = hostCtx is ScreenAccessibility
        val windowType = if (isA11y) LayoutParams.TYPE_ACCESSIBILITY_OVERLAY else LayoutParams.TYPE_APPLICATION_OVERLAY
        val root = RimView(hostCtx)
        val params = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT,
            windowType, REQUIRED or LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT).apply {
            title = TITLE
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 30) {
                setFitInsetsTypes(0)
                layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        if (captureHidden) root.visibility = View.INVISIBLE
        view = root
        generation++
        root.vote = root.bindWindowPacing(manager, params)
        manager.addView(root, params)
        if (isA11y) {
            // View.getAccessibilityWindowId isn't a public SDK API. Take only the
            // ID from this exact app-created View's own local node after attach.
            root.post {
                if (view !== root) return@post
                root.verifyIdentity()
                if (!matchesWindow(root.verifiedId)) {
                    retired = owner
                    hide()
                }
            }
        }
    }

    fun hide() {
        glowRegistry.setGlow(Display.DEFAULT_DISPLAY, false)
        val previous = view ?: return
        view = null
        generation++
        previous.stop()
        previous.vote?.visible(false)
        runCatching { previous.context.getSystemService(WindowManager::class.java)?.removeViewImmediate(previous) }
    }

    internal fun detachedCheck(): () -> Boolean {
        val old = view
        return { old?.isAttachedToWindow != true }
    }

    /** Never record or persist these local visual coordinates. */
    fun ripple(x: Int, y: Int) {
        val root = view ?: return
        main.post { if (view === root && visible) root.pulse(x, y) }
    }

    fun ripple(node: AccessibilityNodeInfo) {
        runCatching {
            val bounds = android.graphics.Rect().also(node::getBoundsInScreen)
            if (!bounds.isEmpty) ripple(bounds.centerX(), bounds.centerY())
        }
    }
}

private class RimView(context: Context) : View(context) {
    var vote: WindowVote? = null
    @Volatile var verifiedId = -1
        private set
    private val density = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * density
    }
    private val path = Path()
    private val radii = FloatArray(8)
    private var shader: Shader? = null
    private val rotate = Matrix()
    private val scheduler = Choreographer.getInstance()
    private var scheduled = false
    private val draw = Choreographer.FrameCallback {
        scheduled = false
        if (isAttachedToWindow && isShown) invalidate()
    }
    private var style = Rim.Running
    private var limited = false
    private var transition = 0L
    private var rippleStart = 0L
    private var touchX = 0
    private var touchY = 0

    init {
        isFocusable = false
        isClickable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    @Suppress("DEPRECATION")
    fun verifyIdentity() {
        verifiedId = runCatching {
            val info = createAccessibilityNodeInfo()
            try { info.windowId } finally { if (Build.VERSION.SDK_INT < 33) info.recycle() }
        }.getOrDefault(-1)
    }

    fun update(next: Rim, saver: Boolean) {
        if (next == style && limited == saver) return
        if (style != next) {
            transition = SystemClock.uptimeMillis()
            if (!saver && next != Rim.Running) {
                val feedback = when {
                    Build.VERSION.SDK_INT < 30 -> android.view.HapticFeedbackConstants.CLOCK_TICK
                    next == Rim.Done -> android.view.HapticFeedbackConstants.CONFIRM
                    else -> android.view.HapticFeedbackConstants.REJECT
                }
                post { if (isAttachedToWindow && style == next) performHapticFeedback(feedback) }
            }
        }
        style = next
        limited = saver
        if (limited || style != Rim.Running) stop()
        invalidate()
    }

    fun pulse(x: Int, y: Int) {
        if (limited || style != Rim.Running || x !in 0 until width || y !in 0 until height) return
        touchX = x
        touchY = y
        rippleStart = SystemClock.uptimeMillis()
        cancelFrame()
        postInvalidateOnAnimation()
    }

    private fun cancelFrame() {
        scheduler.removeFrameCallback(draw)
        scheduled = false
    }

    fun stop() {
        cancelFrame()
        rippleStart = 0
        touchX = 0
        touchY = 0
    }

    override fun onDetachedFromWindow() {
        verifiedId = -1
        stop()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        stop()
        shader = if (Build.VERSION.SDK_INT >= 33) runCatching { iceShader(w, h) }.getOrNull() else null
        if (shader == null) shader = SweepGradient(w / 2f, h / 2f,
            intArrayOf(0xff77bfff.toInt(), 0xffb4f3ff.toInt(), 0xff75cffa.toInt(),
                0xffe3fdff.toInt(), 0xff77bfff.toInt()), null)
        outline(rootWindowInsets)
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        outline(insets)
        return super.onApplyWindowInsets(insets)
    }

    private fun outline(insets: WindowInsets?) {
        val half = line.strokeWidth * .5f
        if (width <= half * 2f || height <= half * 2f) return
        // RoundedCorner order TL, TR, BR, BL. Respect asymmetric radii and a
        // square or unavailable corner; don't invent an OEM pixel offset.
        for (i in 0..3) {
            val value = if (Build.VERSION.SDK_INT >= 31)
                insets?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT + i)?.radius?.toFloat() ?: 0f else 0f
            radii[2 * i] = (value - half).coerceAtLeast(0f)
            radii[2 * i + 1] = radii[2 * i]
        }
        path.reset()
        path.addRoundRect(RectF(half, half, width - half, height - half), radii, Path.Direction.CW)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (!canvas.isHardwareAccelerated || path.isEmpty) return
        val now = SystemClock.uptimeMillis()
        val phase = if (limited) 0f else RefreshPolicy.phase(now)
        val elapsed = (now - transition).coerceAtLeast(0L)
        val ripple = !limited && rippleStart > 0 && now - rippleStart < RefreshPolicy.RIPPLE_MS
        val changing = !limited && when (style) {
            Rim.Done -> elapsed < RefreshPolicy.DONE_MS
            Rim.Guard -> elapsed < 200L
            Rim.Running -> ripple
        }
        line.shader = null
        when (style) {
            Rim.Guard -> {
                line.color = Color.rgb(255, 182, 66)
                line.alpha = if (changing) 105 + (elapsed * 85 / 200).toInt() else 190
            }
            Rim.Done -> {
                line.color = Color.rgb(80, 210, 148)
                line.alpha = if (limited) 130 else (150 * (1 - elapsed / RefreshPolicy.DONE_MS.toFloat()))
                    .toInt().coerceIn(0, 150)
            }
            Rim.Running -> {
                val effect = shader
                if (Build.VERSION.SDK_INT >= 33 && effect is RuntimeShader) {
                    effect.setFloatUniform("phase", phase)
                } else {
                    rotate.setRotate(phase * 360f, width / 2f, height / 2f)
                    effect?.setLocalMatrix(rotate)
                }
                line.shader = effect
                line.alpha = if (limited) 116 else 164
            }
        }
        canvas.drawPath(path, line)
        if (ripple) {
            val p = (now - rippleStart) / RefreshPolicy.RIPPLE_MS.toFloat()
            ring.color = Color.rgb(86, 178, 250)
            ring.alpha = (160 * (1 - p)).toInt().coerceIn(0, 160)
            canvas.drawCircle(touchX.toFloat(), touchY.toFloat(), (9 + 25 * p) * density, ring)
        } else if (rippleStart != 0L) {
            rippleStart = 0
            touchX = 0
            touchY = 0
        }
        vote?.base(when {
            changing -> PacingWorkload.INTERACTING
            limited || style != Rim.Running -> PacingWorkload.IDLE
            else -> PacingWorkload.AMBIENT
        })
        if (!scheduled && !limited && (changing || style == Rim.Running)) {
            scheduled = true
            if (changing) scheduler.postFrameCallback(draw)
            else scheduler.postFrameCallbackDelayed(draw, RefreshPolicy.AMBIENT_MS - 6L)
        }
    }
}

@RequiresApi(33)
private fun iceShader(width: Int, height: Int): Shader = RuntimeShader("""
    uniform float2 extent;
    uniform float phase;
    half4 main(float2 p) {
        float2 v = p / max(extent, float2(1.0)) - 0.5;
        float angle = atan(v.y, v.x) - phase * 6.2831853;
        half bloom = half(pow(max(0.0, 0.5 + 0.5 * cos(angle)), 9.0));
        half3 ink = mix(half3(0.38, 0.74, 0.99), half3(0.82, 0.99, 1.0), bloom);
        return half4(ink, 1.0);
    }
""").apply {
    setFloatUniform("extent", width.toFloat(), height.toFloat())
    setFloatUniform("phase", 0f)
}
