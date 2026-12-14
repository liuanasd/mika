package com.wangzan101.mika.pocket

import com.wangzan101.mika.ui.components.bindWindowPacing
import android.content.Context
import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.wangzan101.mika.R
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.i18n.tr

/** One instance per TaskService; all sensors and windows are managed on the main thread. */
class PocketGuardManager(private val context: Context) : SensorEventListener, GuardLifecycle.Port {
    private val main = Handler(Looper.getMainLooper())
    private val settings = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val proximity = sensors?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
    private val light = sensors?.getDefaultSensor(Sensor.TYPE_LIGHT)
    private val lifecycle = GuardLifecycle(this)
    private var active = false
    private var monitoring = false
    private var closed = false
    private var detector = PocketDetector()
    private var completionGate: CompletionLockGate? = null
    private var guardSuspended = false
    private var distance = Float.NaN
    private var lux = Float.NaN
    private var guard: View? = null
    private var windowManager: WindowManager? = null
    private var owner: ScreenAccessibility? = null
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == ENABLED || key == LOCK_ON_COMPLETION) main.post { refresh() }
    }
    private val retryStart = Runnable { if (!closed) refresh() }
    private val timer = object : Runnable {
        override fun run() {
            if (!monitoring) return
            evaluate()
            main.postDelayed(this, 250)
        }
    }

    init { settings.registerOnSharedPreferenceChangeListener(listener) }

    fun setTasksActive(value: Boolean) { main.post { if (!closed) { active = value; refresh() } } }
    private fun refresh() {
        val guardEnabled = settings.getBoolean(ENABLED, false)
        if (!guardEnabled) removeGuard()
        val enabled = guardEnabled || settings.getBoolean(LOCK_ON_COMPLETION, false)
        if (!enabled || !active) main.removeCallbacks(retryStart)
        lifecycle.update(enabled, active)
    }
    fun close() {
        main.post {
            if (closed) return@post
            closed = true
            main.removeCallbacks(retryStart)
            settings.unregisterOnSharedPreferenceChangeListener(listener)
            lifecycle.close()
        }
    }

    override fun start(): Boolean {
        if (monitoring) return true
        if (proximity == null || light == null) {
            Log.w(TAG, "pocket guard unavailable: missing sensors")
            return false
        }
        detector = PocketDetector()
        distance = Float.NaN
        lux = Float.NaN
        val p = sensors.registerListener(this, proximity, SensorManager.SENSOR_DELAY_NORMAL)
        val l = sensors.registerListener(this, light, SensorManager.SENSOR_DELAY_NORMAL)
        if (!p || !l) {
            sensors.unregisterListener(this)
            Log.w(TAG, "pocket guard unavailable: sensor registration failed")
            main.removeCallbacks(retryStart)
            main.postDelayed(retryStart, 10_000)
            return false
        }
        main.removeCallbacks(retryStart)
        monitoring = true
        main.post(timer)
        return true
    }

    override fun stop() {
        completionGate?.cancel()
        guardSuspended = false
        main.removeCallbacks(retryStart)
        monitoring = false
        main.removeCallbacks(timer)
        sensors?.unregisterListener(this)
        removeGuard()
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_PROXIMITY -> distance = event.values[0]
            Sensor.TYPE_LIGHT -> lux = event.values[0]
        }
        evaluate()
    }
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun evaluate() {
        if (!monitoring) return
        val service = ScreenAccessibility.instance.value
        if (guard != null && owner !== service) { removeGuard(); detector.failed() }
        val nowMs = SystemClock.elapsedRealtime()
        val ready = !distance.isNaN() && !lux.isNaN() && proximity != null
        val covered = ready && distance < proximity!!.maximumRange && lux < DARK_LUX_THRESHOLD
        val away = ready && distance >= proximity!!.maximumRange
        if (!covered) completionGate?.cancel()
        // 移开遮挡并持续 600ms 未再遮挡时自动退出防误触，无需每次手动拖动滑块
        if (guard != null && detector.shouldAutoDismiss(covered, ready, away, nowMs)) {
            removeGuard()
            return
        }
        if (!guardSuspended && settings.getBoolean(ENABLED, false) && detector.update(covered, ready, away, nowMs)) {
            if (service == null || !showGuard(service)) detector.failed()
        }
    }

    private fun isCovered(): Boolean = monitoring && !distance.isNaN() && !lux.isNaN() &&
        proximity != null && distance < proximity.maximumRange && lux < DARK_LUX_THRESHOLD
    private fun needsLock(): Boolean = context.getSystemService(PowerManager::class.java)?.isInteractive == true &&
        context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false

    suspend fun onTaskResumed() = withContext(Dispatchers.Main.immediate) {
        if (guardSuspended) {
            guardSuspended = false
            detector = PocketDetector()
            evaluate()
        }
    }

    /** A waiting task may be covered later; keep watching until it resumes or the screen locks. */
    suspend fun lockWhileWaitingIfCovered(idle: () -> Boolean) = withContext(Dispatchers.Main.immediate) {
        while (true) {
            if (settings.getBoolean(LOCK_ON_COMPLETION, false) && idle() && isCovered() && needsLock()) {
                lockAfterStopIfCovered(idle)
                if (!needsLock()) return@withContext
            }
            delay(100)
        }
    }

    /** Checks while sensor monitoring is active; aborts if the task resumes or coverage changes. */
    suspend fun lockAfterStopIfCovered(idle: () -> Boolean) = withContext(Dispatchers.Main.immediate) {
        val gate = CompletionLockGate()
        if (!gate.begin(settings.getBoolean(LOCK_ON_COMPLETION, false), true, idle() && needsLock(), isCovered(), SystemClock.elapsedRealtime())) return@withContext
        completionGate?.cancel()
        completionGate = gate
        try {
            repeat(10) {
                delay(50)
                if (gate.observe(settings.getBoolean(LOCK_ON_COMPLETION, false), idle() && needsLock(), isCovered(), SystemClock.elapsedRealtime())) {
                    val service = ScreenAccessibility.instance.value
                    if (service == null || !service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)) {
                        Log.w(TAG, "completion lock unavailable")
                    } else {
                        guardSuspended = true
                        removeGuard()
                    }
                    return@withContext
                }
            }
        } finally {
            if (completionGate === gate) completionGate = null
        }
    }

    private fun showGuard(service: ScreenAccessibility): Boolean {
        if (guard != null) return true
        val manager = service.getSystemService(WindowManager::class.java)
        val view = GuardView(service) { detector.dismiss(); removeGuard() }
        @Suppress("DEPRECATION")
        view.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        val params = WindowManager.LayoutParams(-1, -1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_FULLSCREEN or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
        // 口袋遮挡期间将亮度压至最低，防发烫省电，退出遮罩时系统自动恢复原亮度
        params.screenBrightness = 0.01f
        if (Build.VERSION.SDK_INT >= 30) {
            params.setFitInsetsTypes(0)
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else {
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        return try {
            view.bindWindowPacing(manager, params)
            manager.addView(view, params)
            windowManager = manager
            guard = view
            owner = service
            true
        } catch (error: RuntimeException) {
            Log.w(TAG, "pocket guard could not attach", error)
            false
        }
    }

    private fun removeGuard() {
        guard?.let { view -> runCatching { windowManager?.removeView(view) } }
        guard = null
        windowManager = null
        owner = null
    }

    companion object {
        const val PREFS = "pocket_guard"
        const val ENABLED = "enabled"
        const val LOCK_ON_COMPLETION = "lock_on_completion"
        private const val DARK_LUX_THRESHOLD = 8f
        private const val TAG = "MikaPocketGuard"

        fun sensorsAvailable(context: Context): Boolean {
            val sensors = context.getSystemService(SensorManager::class.java) ?: return false
            return sensors.getDefaultSensor(Sensor.TYPE_PROXIMITY) != null &&
                sensors.getDefaultSensor(Sensor.TYPE_LIGHT) != null
        }
    }
}

private class GuardView(context: Context, private val dismiss: () -> Unit) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var startX = 0f
    private var currentX = 0f
    private var dragging = false
    init {
        contentDescription = tr(R.string.pocket_guard_exit)
        isFocusable = true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
        info.isClickable = true
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (action == AccessibilityNodeInfo.ACTION_CLICK) {
            dismiss()
            return true
        }
        return super.performAccessibilityAction(action, arguments)
    }
    private fun dp(n: Float) = n * resources.displayMetrics.density

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (Build.VERSION.SDK_INT >= 29) systemGestureExclusionRects = listOf(Rect(0, 0, w, h))
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // 1. 深空半透遮罩：清晰告知处于防误触状态，避免用户误以为手机卡死无响应
        canvas.drawColor(0xCC090D18.toInt())

        // 2. 居中 Aura 防误触提示徽标与说明
        val cy = height * 0.42f
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(2.5f)
        paint.color = 0xFF38BDF8.toInt()
        canvas.drawCircle(width / 2f, cy - dp(42f), dp(22f), paint)
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 20f, resources.displayMetrics)
        canvas.drawText("Aura 防误触保护中", width / 2f, cy + dp(12f), paint)
        paint.color = 0xB8CBD5E1.toInt()
        paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13.5f, resources.displayMetrics)
        canvas.drawText("移开顶部遮挡自动退出 · 后台任务持续运行中", width / 2f, cy + dp(38f), paint)

        // 3. 底部高容错极光解锁滑轨（单手滑动 45% 即可解锁）
        val left = dp(24f); val right = width - dp(24f); val bottom = height - dp(40f); val top = bottom - dp(66f)
        val trackRadius = dp(33f)
        val maxSlide = (right - left - dp(62f)).coerceAtLeast(1f)
        val slideOffset = if (dragging) (currentX - startX).coerceIn(0f, maxSlide) else 0f
        val progress = (slideOffset / maxSlide).coerceIn(0f, 1f)

        paint.color = 0xE6141C2F.toInt()
        canvas.drawRoundRect(left, top, right, bottom, trackRadius, trackRadius, paint)
        if (slideOffset > dp(4f)) {
            paint.color = 0x6638BDF8.toInt()
            canvas.drawRoundRect(left, top, left + dp(62f) + slideOffset, bottom, trackRadius, trackRadius, paint)
        }

        paint.color = if (progress >= UNLOCK_RATIO) 0xFF38BDF8.toInt() else Color.WHITE
        paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15.5f, resources.displayMetrics)
        paint.textAlign = Paint.Align.CENTER
        val label = if (progress >= UNLOCK_RATIO) "松手即可退出防误触" else tr(R.string.pocket_guard_exit)
        val availableWidth = (right - left - dp(120f)).coerceAtLeast(0f)
        if (paint.measureText(label) > availableWidth && availableWidth > 0f) {
            paint.textSize *= availableWidth / paint.measureText(label)
        }
        val textBaseline = (top + bottom - paint.fontMetrics.ascent - paint.fontMetrics.descent) / 2
        canvas.drawText(label, width / 2f + dp(14f), textBaseline, paint)

        paint.color = if (progress >= UNLOCK_RATIO) 0xFF38BDF8.toInt() else 0xFF6366F1.toInt()
        val cx = left + dp(31f) + slideOffset
        canvas.drawCircle(cx, (top + bottom) / 2, dp(25f), paint)
        paint.color = Color.WHITE; paint.textSize = dp(24f)
        canvas.drawText("›", cx, (top + bottom) / 2 + dp(8f), paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val left = dp(24f); val right = width - dp(24f); val bottom = height - dp(40f); val top = bottom - dp(66f)
        val maxSlide = (right - left - dp(62f)).coerceAtLeast(1f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 放宽起始触控热区（水平 96dp + 垂直 ±16dp），单手拇指更易抓取
                dragging = event.x in (left - dp(12f))..(left + dp(96f)) && event.y in (top - dp(16f))..(bottom + dp(16f))
                if (dragging) performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                startX = event.x; currentX = event.x; invalidate()
            }
            MotionEvent.ACTION_MOVE -> if (dragging) { currentX = event.x; invalidate() }
            MotionEvent.ACTION_UP -> {
                if (dragging && (event.x - startX) >= maxSlide * UNLOCK_RATIO) {
                    performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM)
                    dismiss()
                }
                dragging = false; invalidate()
            }
            MotionEvent.ACTION_CANCEL -> { dragging = false; invalidate() }
        }
        return true
    }

    companion object {
        private const val UNLOCK_RATIO = 0.45f
    }
}
