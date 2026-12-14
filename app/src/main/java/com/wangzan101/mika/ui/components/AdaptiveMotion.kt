package com.wangzan101.mika.ui.components

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import android.view.Window
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import com.wangzan101.mika.ui.theme.MikaTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Process lifetime observers. No foreground service, timers or polling. */
internal object MotionBudget {
    private val mutable = MutableStateFlow(false)
    val limited = mutable.asStateFlow()

    fun install(app: Context) {
        val power = app.getSystemService(PowerManager::class.java) ?: return
        fun refresh() {
            mutable.value = power.isPowerSaveMode ||
                power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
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

/** Only visible animated elements subscribe. Delay before requesting a vsync
 * instead of waking for every 120/144 Hz frame and dropping most of them. */
@Composable
internal fun ambientPhase(active: Boolean): State<Float>? {
    if (!active || MikaTheme.reduceMotion) return null
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    if (!lifecycle.currentStateFlow.collectAsState().value.isAtLeast(Lifecycle.State.STARTED)) return null
    val host = LocalView.current
    return produceState(RefreshPolicy.phase(SystemClock.uptimeMillis()), host) {
        val clock = Choreographer.getInstance()
        val frame = object : Choreographer.FrameCallback {
            override fun doFrame(time: Long) {
                if (host.isShown && host.windowVisibility == View.VISIBLE) {
                    value = RefreshPolicy.phase(time / 1_000_000L)
                }
                clock.postFrameCallbackDelayed(this, RefreshPolicy.AMBIENT_MS - 6L)
            }
        }
        clock.postFrameCallback(frame)
        awaitDispose { clock.removeFrameCallback(frame) }
    }
}

/** One vote on the Activity window covers drawer, replay, editor, settings,
 * and the home canvas. Never change resolution or force a particular mode id.
 * Delayed expiry is a single callback; an idle reader schedules no frames. */
internal class WindowMotion(private val window: Window) : NestedScrollConnection {
    private var awake = false
    private var stream = false
    private var until = 0L
    private var applied = -1f
    private val vsync = Choreographer.getInstance()
    private var armed = false
    private val expiry = Choreographer.FrameCallback {
        armed = false
        applyVote()
    }

    fun foreground(value: Boolean) {
        awake = value
        if (value) interaction() else {
            until = 0
            vsync.removeFrameCallback(expiry)
            armed = false
            applyVote()
        }
    }

    fun streaming(value: Boolean) {
        stream = value
        applyVote()
    }

    fun interaction() {
        if (!awake) return
        val now = SystemClock.uptimeMillis()
        val alreadyActive = now < until
        until = now + 540L
        if (!alreadyActive) applyVote()
    }

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (available != Offset.Zero) interaction()
        return Offset.Zero
    }

    private fun applyVote() {
        val root = window.decorView
        val remaining = until - SystemClock.uptimeMillis()
        val state = when {
            !awake -> RefreshPolicy.Activity.Idle
            remaining > 0 -> RefreshPolicy.Activity.Touch
            stream -> RefreshPolicy.Activity.Stream
            else -> RefreshPolicy.Activity.Idle
        }
        if (awake && remaining > 0 && !armed) {
            armed = true
            vsync.postFrameCallbackDelayed(expiry, remaining)
        }
        val display = root.display ?: @Suppress("DEPRECATION") window.windowManager.defaultDisplay
        val current = display.mode
        val max = display.supportedModes.filter {
            it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight
        }.maxOfOrNull { it.refreshRate } ?: current.refreshRate
        val workload = when (state) {
            RefreshPolicy.Activity.Touch -> PacingWorkload.INTERACTING
            RefreshPolicy.Activity.Stream -> PacingWorkload.STREAMING
            RefreshPolicy.Activity.Ambient -> PacingWorkload.AMBIENT
            RefreshPolicy.Activity.Idle -> PacingWorkload.IDLE
        }
        val fps = FramePacingPolicy.targetFps(
            PacingSignals(workload, powerSave = MotionBudget.limited.value, thermalSevereOrAbove = MotionBudget.limited.value),
            max,
        )
        val rate = if (fps == 0) 0f else fps.toFloat()
        if (applied == rate) return
        applied = rate
        runCatching {
            // A normal View/Compose window has no public writable Surface. The
            // compositor consumes these votes directly (and ARR on API 35+).
            if (Build.VERSION.SDK_INT >= 35) root.requestedFrameRate = when {
                rate == 0f -> View.REQUESTED_FRAME_RATE_CATEGORY_LOW
                state == RefreshPolicy.Activity.Touch -> View.REQUESTED_FRAME_RATE_CATEGORY_HIGH
                else -> rate
            }
            val params = window.attributes
            params.preferredDisplayModeId = 0
            params.preferredRefreshRate = rate
            window.attributes = params
        }
    }
}
