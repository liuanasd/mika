package com.wangzan101.mika.capsule

import android.os.Build
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalView
import com.wangzan101.mika.ui.components.RefreshPolicy
import com.wangzan101.mika.ui.components.FramePacingPolicy
import com.wangzan101.mika.ui.components.PacingSignals
import com.wangzan101.mika.ui.components.PacingWorkload
import com.wangzan101.mika.ui.theme.MikaTheme

/** The island has its own window; the Activity vote cannot pace this ComposeView.
 * Never change WindowManager geometry or intercept a pointer just to request a rate. */
@Composable
internal fun Modifier.islandFrameRate(open: Boolean, ambient: Boolean, voice: Boolean): Modifier {
    if (Build.VERSION.SDK_INT < 35) return this
    val host = LocalView.current
    val limited = MikaTheme.reduceMotion
    val vote = remember(host) { IslandVote(host, open) }
    DisposableEffect(vote) {
        vote.attach()
        onDispose { vote.detach() }
    }
    SideEffect { vote.update(open, ambient, voice, limited) }
    return nestedScroll(vote)
}

@RequiresApi(35)
private class IslandVote(private val view: View, private var open: Boolean) :
    NestedScrollConnection, Choreographer.FrameCallback {
    private val clock = Choreographer.getInstance()
    private var saved = View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT
    private var base = View.REQUESTED_FRAME_RATE_CATEGORY_LOW
    private var limited = false
    private var attached = false
    private var armed = false
    private var panelHz = 0f
    private var until = 0L

    fun attach() {
        saved = view.requestedFrameRate
        // Read once for this overlay. The system still arbitrates the actual rate.
        panelHz = view.display?.mode?.refreshRate ?: 0f
        attached = true
    }

    fun update(nextOpen: Boolean, ambient: Boolean, voice: Boolean, reduce: Boolean) {
        val transition = open != nextOpen
        open = nextOpen
        limited = reduce
        val workload = when {
            voice -> RefreshPolicy.Activity.Stream
            ambient -> RefreshPolicy.Activity.Ambient
            else -> RefreshPolicy.Activity.Idle
        }
        base = RefreshPolicy.requested(workload, panelHz, limited)
            .takeIf { it > 0f } ?: View.REQUESTED_FRAME_RATE_CATEGORY_LOW
        // v4.4 C06-2: delegate to the unified policy; IDLE (fps 0) stops active redraw.
        val pacingWorkload = when {
            voice -> PacingWorkload.STREAMING
            ambient -> PacingWorkload.AMBIENT
            open -> PacingWorkload.INTERACTING
            else -> PacingWorkload.IDLE
        }
        val fps = FramePacingPolicy.targetFps(PacingSignals(pacingWorkload, reduceMotion = limited), panelHz)
        if (limited || fps == 0) cancel()
        if (transition && !limited && fps > 0) interact() else applyVote()
    }

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        // Includes inertial motion, but does not consume any of the scroll.
        if (attached && !limited && available != Offset.Zero) interact()
        return Offset.Zero
    }

    private fun interact() {
        until = SystemClock.uptimeMillis() + 260L
        if (!armed) applyVote()
    }

    override fun doFrame(frameTimeNanos: Long) {
        armed = false
        applyVote()
    }

    private fun applyVote() {
        if (!attached) return
        val remaining = until - SystemClock.uptimeMillis()
        val target = if (remaining > 0L) View.REQUESTED_FRAME_RATE_CATEGORY_HIGH else base
        if (view.requestedFrameRate != target) view.requestedFrameRate = target
        // Only the end of a gesture/transition needs a callback. No idle timer.
        if (remaining > 0L && !armed) {
            armed = true
            clock.postFrameCallbackDelayed(this, remaining)
        }
    }

    private fun cancel() {
        if (armed) clock.removeFrameCallback(this)
        armed = false
        until = 0L
    }

    fun detach() {
        cancel()
        attached = false
        view.requestedFrameRate = saved
    }
}
