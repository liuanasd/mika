package com.wangzan101.mika.capsule

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.content.Intent
import android.view.ViewTreeObserver
import com.wangzan101.mika.ui.MainActivity
import com.wangzan101.mika.ui.components.WindowVote
import com.wangzan101.mika.ui.components.applyWindowPacing
import java.lang.ref.WeakReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Mika 自己的界面(对话页、网页接管页等任一 Activity)此刻是否看得见:数已经 onStart、还没 onStop 的 Activity。
 * 转屏这类重建时旧的先停、新的再起,中间不算离开前台。由 App 在启动时登记,只在主线程回调。
 */
class AppForeground : Application.ActivityLifecycleCallbacks {
    private var started = 0
    /** 因为重建而停下、新实例还没起来的个数。 */
    private var recreating = 0
    private val _visible = MutableStateFlow(false)
    val visible: StateFlow<Boolean> = _visible.asStateFlow()

    override fun onActivityStarted(activity: Activity) {
        if (recreating > 0) recreating-- else started++
        _visible.value = started > 0
    }

    override fun onActivityStopped(activity: Activity) {
        if (activity.isChangingConfigurations) recreating++ else started = (started - 1).coerceAtLeast(0)
        _visible.value = started > 0
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    private var resumed: WeakReference<Activity>? = null
    // MainActivity supplies finer-grained touch, nested-scroll and stream
    // signals. The other Mika activities share launch/scroll/idle pacing.
    private val otherWindows = mutableMapOf<Activity, () -> Unit>()
    override fun onActivityResumed(activity: Activity) {
        resumed = WeakReference(activity)
        if (activity is MainActivity || activity in otherWindows) return
        val window = activity.window ?: return
        val vote = WindowVote { applyWindowPacing(window, it) }
        val scroll = ViewTreeObserver.OnScrollChangedListener { vote.interaction() }
        window.decorView.viewTreeObserver.addOnScrollChangedListener(scroll)
        vote.visible(true)
        vote.interaction()
        otherWindows[activity] = {
            vote.visible(false)
            val observer = window.decorView.viewTreeObserver
            if (observer.isAlive) observer.removeOnScrollChangedListener(scroll)
        }
    }
    override fun onActivityPaused(activity: Activity) {
        otherWindows.remove(activity)?.invoke()
        if (resumed?.get() === activity) resumed = null
    }

    /** A real visible launcher, not a background trampoline. Main thread only. */
    internal fun launchFromVisibleActivity(intent: Intent): Boolean {
        val owner = resumed?.get()?.takeIf { !it.isFinishing && !it.isDestroyed && it.hasWindowFocus() }
            ?: return false
        owner.startActivity(intent)
        return true
    }
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) {
        otherWindows.remove(activity)?.invoke()
    }
}
