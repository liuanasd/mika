package com.wangzan101.mika.ui.components

import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.motionEventSpy
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/** Called inside the dialog's own composition, never on the launching Activity.
 * The confirmButton of Material AlertDialog is a composable slot, not its onClick.
 * No layout node, extra padding, flags, or permission changes. */
@Composable
internal fun PaceMikaDialog() {
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(view, lifecycle) {
        val provider = generateSequence(view) { it.parent as? View }
            .filterIsInstance<DialogWindowProvider>().firstOrNull()
        val window = provider?.window?.takeIf { it.decorView === view.rootView }
        val binding = window?.paceMikaDialog(lifecycle)
        onDispose { binding?.close() }
    }
}

/** Only a Window obtained from our content's DialogWindowProvider or from the
 * dialog just created by Mika. No window enumeration or Activity fallback. */
internal fun Window.paceMikaDialog(lifecycle: Lifecycle): AutoCloseable {
    val vote = WindowVote { applyWindowPacing(this, it) }
    val binding = decorView.trackTransientWindow(lifecycle, vote)
    val original = callback ?: return binding
    // Observe, then delegate exactly once. Never consume or retain events.
    val observed = object : Window.Callback by original {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            vote.interaction()
            return original.dispatchTouchEvent(event)
        }
        override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_SCROLL) vote.interaction()
            return original.dispatchGenericMotionEvent(event)
        }
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            vote.interaction()
            return original.dispatchKeyEvent(event)
        }
    }
    callback = observed
    return AutoCloseable {
        if (callback === observed) callback = original
        binding.close()
    }
}

/** Material DropdownMenu uses a PopupLayout, not a DialogWindowProvider.
 * Materialize in its own content and accept only our application sub-panel. */
@OptIn(ExperimentalComposeUiApi::class)
internal fun mikaMenuPacing(): Modifier = Modifier.composed {
    val root = LocalView.current.rootView
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val vote = remember(root) {
        WindowVote { state ->
            val params = root.layoutParams as? WindowManager.LayoutParams
            if (params != null && isMikaMenuWindow(params.type, params.packageName, root.context.applicationContext.packageName)) {
                val fps = applyWindowPacing(root, state)
                if (params.preferredRefreshRate != fps) {
                    params.preferredRefreshRate = fps
                    if (root.isAttachedToWindow) runCatching {
                        root.context.getSystemService(WindowManager::class.java)?.updateViewLayout(root, params)
                    }
                }
            }
        }
    }
    DisposableEffect(root, lifecycle, vote) {
        val binding = root.trackTransientWindow(lifecycle, vote)
        onDispose { binding.close() }
    }
    this.motionEventSpy { vote.interaction() }
        .onPreviewKeyEvent { vote.interaction(); false }
}

/** Only attach listeners while this transient root exists. Focus loss (e.g.
 * another dialog), backgrounding and detach all cancel the bounded boost. */
private fun View.trackTransientWindow(lifecycle: Lifecycle, vote: WindowVote): AutoCloseable {
    var visible = false
    fun refresh() {
        val next = isAttachedToWindow && isShown && windowVisibility == View.VISIBLE &&
            hasWindowFocus() && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        if (visible == next) return
        visible = next
        vote.visible(next)
        if (next) vote.interaction()
    }
    val focus = ViewTreeObserver.OnWindowFocusChangeListener { refresh() }
    val layout = ViewTreeObserver.OnGlobalLayoutListener { refresh() }
    val scroll = ViewTreeObserver.OnScrollChangedListener { vote.interaction() }
    val owner = LifecycleEventObserver { _, _ -> refresh() }
    val attachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            v.viewTreeObserver.apply {
                addOnWindowFocusChangeListener(focus)
                addOnGlobalLayoutListener(layout)
                addOnScrollChangedListener(scroll)
            }
            refresh()
        }
        override fun onViewDetachedFromWindow(v: View) {
            v.viewTreeObserver.takeIf { it.isAlive }?.apply {
                removeOnWindowFocusChangeListener(focus)
                removeOnGlobalLayoutListener(layout)
                removeOnScrollChangedListener(scroll)
            }
            visible = false
            vote.visible(false)
        }
    }
    addOnAttachStateChangeListener(attachment)
    if (isAttachedToWindow) attachment.onViewAttachedToWindow(this)
    lifecycle.addObserver(owner)
    return AutoCloseable {
        lifecycle.removeObserver(owner)
        removeOnAttachStateChangeListener(attachment)
        attachment.onViewDetachedFromWindow(this)
    }
}
