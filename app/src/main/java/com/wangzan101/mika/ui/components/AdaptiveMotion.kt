package com.wangzan101.mika.ui.components

import android.os.SystemClock
import android.view.Choreographer
import android.view.View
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
        val frame = object : Choreographer.FrameCallback, android.view.ViewTreeObserver.OnGlobalLayoutListener {
            var scheduled = false
            fun visible() = host.isShown && host.windowVisibility == View.VISIBLE
            override fun onGlobalLayout() {
                if (!scheduled && visible()) {
                    scheduled = true
                    clock.postFrameCallback(this)
                }
            }
            override fun doFrame(time: Long) {
                scheduled = visible()
                if (!scheduled) return
                value = RefreshPolicy.phase(time / 1_000_000L)
                clock.postFrameCallbackDelayed(this, RefreshPolicy.AMBIENT_MS - 6L)
            }
        }
        val observer = host.viewTreeObserver
        observer.addOnGlobalLayoutListener(frame)
        frame.onGlobalLayout()
        awaitDispose {
            clock.removeFrameCallback(frame)
            if (observer.isAlive) observer.removeOnGlobalLayoutListener(frame)
        }
    }
}

/** The Activity's own window covers the drawer, settings and canvas. */
internal class WindowMotion(apply: (PacingWorkload) -> Unit) : NestedScrollConnection {
    private val vote = WindowVote(apply)
    fun foreground(value: Boolean) {
        vote.visible(value)
        if (value) interaction()
    }
    fun streaming(value: Boolean) = vote.base(if (value) PacingWorkload.STREAMING else PacingWorkload.IDLE)
    fun interaction() = vote.interaction()

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (available != Offset.Zero) interaction()
        return Offset.Zero
    }
}

/** The Compose content shares its root overlay's single vote, including on
 * pre-ARR devices. Do not let a parent HIGH hint mask the island's LOW vote. */
internal val LocalOverlayVote = androidx.compose.runtime.staticCompositionLocalOf<WindowVote?> { null }
