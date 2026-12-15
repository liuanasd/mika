package com.wangzan101.mika.ui.components

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.Choreographer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Process lifetime observers. No foreground service, timers or polling. */
internal object MotionBudget {
    private val mutable = MutableStateFlow(false)
    val limited = mutable.asStateFlow()

    @Volatile private var limits = PacingSignals(PacingWorkload.IDLE)
    fun signals(workload: PacingWorkload) = limits.copy(workload = workload)
    // Installation, subscriptions and both platform callbacks run on main.
    private val voters = mutableSetOf<WindowVote>()
    fun subscribe(voter: WindowVote) { voters.add(voter) }
    fun unsubscribe(voter: WindowVote) { voters.remove(voter) }

    fun install(app: Context) {
        val power = app.getSystemService(PowerManager::class.java) ?: return
        fun refresh() {
            val thermal = power.currentThermalStatus
            val updated = PacingSignals(PacingWorkload.IDLE, power.isPowerSaveMode,
                thermal >= PowerManager.THERMAL_STATUS_SEVERE,
                thermal >= PowerManager.THERMAL_STATUS_MODERATE)
            if (updated == limits) return
            limits = updated
            mutable.value = updated.powerSave || updated.reduceMotion
            voters.toList().forEach { it.refresh(force = true) }
        }
        refresh()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = refresh()
        }
        val filter = IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else app.registerReceiver(receiver, filter)
        runCatching { power.addThermalStatusListener(app.mainExecutor) { refresh() } }
    }
}

/** A single delayed expiry per visible window, never a render loop. Extending
 * a fling only changes its deadline. This class does not invalidate views. */
internal class WindowVote(private val apply: (PacingWorkload) -> Unit) : Choreographer.FrameCallback {
    private val pulse = PacingPulse()
    private val clock = Choreographer.getInstance()
    private var armed = false
    private var last: PacingWorkload? = null

    fun visible(value: Boolean) {
        if (pulse.visible == value) return
        pulse.visible = value
        if (value) MotionBudget.subscribe(this) else {
            MotionBudget.unsubscribe(this)
            clock.removeFrameCallback(this)
            armed = false
        }
        refresh(force = true)
    }

    fun base(value: PacingWorkload) {
        if (pulse.base == value) return
        pulse.base = value
        if (pulse.visible) refresh()
    }

    fun interaction(durationMs: Long = 540L) {
        if (!pulse.visible) return
        pulse.interact(SystemClock.uptimeMillis(), maxOf(durationMs, 500L))
        refresh()
    }

    override fun doFrame(frameTimeNanos: Long) {
        armed = false
        refresh()
    }

    fun refresh(force: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        val remaining = pulse.remaining(now)
        if (!armed && remaining > 0L) {
            armed = true
            clock.postFrameCallbackDelayed(this, remaining)
        }
        val next = pulse.workload(now)
        if (force || next != last) {
            last = next
            apply(next)
        }
    }
}

/** Register once before addView. A detached or invisible root never owns a
 * boost timer or a power observer. No input listeners or geometry changes. */
internal fun android.view.View.bindWindowPacing(
    manager: android.view.WindowManager,
    params: android.view.WindowManager.LayoutParams,
    workload: PacingWorkload = PacingWorkload.IDLE,
): WindowVote {
    val vote = WindowVote { state ->
        val fps = applyWindowPacing(this, state)
        if (params.preferredRefreshRate != fps) {
            params.preferredRefreshRate = fps
            if (isAttachedToWindow) runCatching { manager.updateViewLayout(this, params) }
        }
    }
    vote.base(workload)
    val binding = object : android.view.View.OnAttachStateChangeListener,
        android.view.ViewTreeObserver.OnGlobalLayoutListener {
        override fun onGlobalLayout() {
            vote.visible(isShown && windowVisibility == android.view.View.VISIBLE)
        }
        override fun onViewAttachedToWindow(v: android.view.View) {
            v.viewTreeObserver.addOnGlobalLayoutListener(this)
            onGlobalLayout()
        }
        override fun onViewDetachedFromWindow(v: android.view.View) {
            v.viewTreeObserver.removeOnGlobalLayoutListener(this)
            vote.visible(false)
        }
    }
    addOnAttachStateChangeListener(binding)
    if (isAttachedToWindow) binding.onViewAttachedToWindow(this)
    return vote
}
