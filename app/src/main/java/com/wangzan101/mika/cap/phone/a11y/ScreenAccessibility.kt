package com.wangzan101.mika.cap.phone.a11y

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.DevPrivacyFence
import com.wangzan101.mika.calls.onCallerLabelEvent
import com.wangzan101.mika.core.screen.uistate.ScreenEvent
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map

/** Mika 的无障碍服务:操作和事件转给当前已连接实例,任务持有旧实例时也能在重连后恢复。 */
open class ScreenAccessibility : AccessibilityService() {

    // A reconnect can reuse this very Service object. A reference equality
    // check alone is not authority to continue a previous cloud execution.
    @Volatile internal var cloudConnection: Any? = null
        private set
    @Volatile private var serviceBound: Boolean = false

    private class DisplayEvent(val displayId: Int, val event: AccessibilityEvent)


    override fun onServiceConnected() {
        cloudConnection = null
        settingsWindow = null
        super.onServiceConnected()
        serviceBound = true
        cloudConnection = Any()
        _instance.value = this
        // 不少 App 把显示结果的文字控件标成「对无障碍不重要」,不读它们就看不到结果;配置文件里已声明,
        // 这里再按运行时补一次,防止系统沿用旧的服务配置；包裹异常防止厂商 ROM 抛错导致 _instance 漏赋值。
        runCatching {
            serviceInfo?.let { info ->
                if (info.flags and AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS == 0) {
                    info.flags = info.flags or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                    serviceInfo = info
                }
            }
        }
        splash = runCatching {
            MainSplashSkip(this) { pkg ->
                val app = application as? com.wangzan101.mika.MikaApp
                app != null && com.wangzan101.mika.settings.FeatureFlags.get(this).splashSkip() &&
                    app.appAccess.current().denial(pkg) == null && !app.phone.smsLogin.privateLoginActive
            }
        }.getOrNull()
        // 配对时读码、引导页打勾都看它;连上和断开各记一句,排查「明明开着却当没开」
        Log.i(TAG, "accessibility service connected")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Log.i(TAG, "accessibility service unbound")
        serviceBound = false
        clearInstance()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        serviceBound = false
        clearInstance()
        super.onDestroy()
    }

    private fun clearInstance() {
        cloudConnection = null
        settingsWindow = null
        _instance.compareAndSet(this, null)
        overlayHost?.closeAll()
        overlayHost = null
        splash?.close()
        splash = null
    }

    /** 用户自己打开 App 时跳开屏广告。 */
    private var splash: MainSplashSkip? = null

    private var overlayHost: OverlayHost? = null
    internal data class SettingsWindow(val generation: Long, val since: Long, val window: Int, val name: String)
    @Volatile internal var settingsWindow: SettingsWindow? = null
        private set

    /** 在用户屏幕上画浮层用的宿主(只在主线程用);服务断开时它加的窗口一起拆掉。 */
    fun overlays(): OverlayHost = overlayHost ?: OverlayHost(this).also { overlayHost = it }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (instance.value == null && serviceBound) {
            if (cloudConnection == null) cloudConnection = Any()
            _instance.compareAndSet(null, this)
        }
        if (instance.value !== this) return
        // Passive zero-friction user demonstration recorder (only active during PAUSED_FOR_HUMAN).
        runCatching {
            val dm = resources.displayMetrics
            com.wangzan101.mika.cloud.UserDemoRecorder.onEvent(event, packageName, dm.widthPixels, dm.heightPixels)
        }
        // 只数主屏上的用户交互,不留文字等内容;回锁义务据此判断用户有没有接着用手机
        if (event.eventType in MAIN_INTERACTIONS && displayOf(event) == Display.DEFAULT_DISPLAY) {
            mainInteractions.incrementAndGet()
            // 用户在主屏上点了别的东西(通知、桌面、别的 App);Mika 自己的浮层(小窗、胶囊)不算
            if (event.eventType in MAIN_TAPS && event.packageName?.toString() != packageName) lastMainTapAt = android.os.SystemClock.uptimeMillis()
        }
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) windowChanges.tryEmit(Unit)
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED || event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val kind = when {
                event.isPassword -> VisualWindowEvents.Kind.STRUCTURAL
                event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
                    event.windowChanges == AccessibilityEvent.WINDOWS_CHANGE_TITLE ->
                    VisualWindowEvents.Kind.TITLE_ONLY
                event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                    event.packageName?.toString() == packageName && event.contentChangeTypes == 0 ->
                    VisualWindowEvents.Kind.OWN_STATE
                event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> VisualWindowEvents.Kind.STATE
                event.windowChanges and (AccessibilityEvent.WINDOWS_CHANGE_ADDED or
                    AccessibilityEvent.WINDOWS_CHANGE_REMOVED or AccessibilityEvent.WINDOWS_CHANGE_PARENT or
                    AccessibilityEvent.WINDOWS_CHANGE_CHILDREN or AccessibilityEvent.WINDOWS_CHANGE_PIP) != 0 ->
                    VisualWindowEvents.Kind.TOPOLOGY
                event.windowChanges and (AccessibilityEvent.WINDOWS_CHANGE_BOUNDS or
                    AccessibilityEvent.WINDOWS_CHANGE_LAYER) != 0 -> VisualWindowEvents.Kind.GEOMETRY
                event.windowChanges and (AccessibilityEvent.WINDOWS_CHANGE_FOCUSED or
                    AccessibilityEvent.WINDOWS_CHANGE_ACTIVE or AccessibilityEvent.WINDOWS_CHANGE_ACCESSIBILITY_FOCUSED) != 0 ->
                    VisualWindowEvents.Kind.FOCUS
                else -> VisualWindowEvents.Kind.STRUCTURAL
            }
            synchronized(visualWindowEvents) {
                val sequence=windowGeneration.incrementAndGet()
                val detail=if(android.os.Build.VERSION.SDK_INT>=34 && event.displayId==Display.DEFAULT_DISPLAY &&
                    (kind==VisualWindowEvents.Kind.GEOMETRY ||
                        (kind==VisualWindowEvents.Kind.OWN_STATE || kind==VisualWindowEvents.Kind.TITLE_ONLY) &&
                            com.wangzan101.mika.capsule.ControlBorder.matchesWindow(event.windowId)))
                    eventGeometry(event.windowId) else null
                val flags=if(event.eventType==AccessibilityEvent.TYPE_WINDOWS_CHANGED) event.windowChanges else 0
                visualWindowEvents.record(sequence,event.windowId,kind,detail,flags)
            }
        }
        val eventDisplayId = displayOf(event)
        com.wangzan101.mika.cloud.SecondarySession.changed(eventDisplayId, event.eventType, event.isPassword)
        if (event.eventType != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_ANNOUNCEMENT
        ) {
            lastEventUptimeByDisplay[eventDisplayId] = android.os.SystemClock.uptimeMillis()
        }
        val app = application as? com.wangzan101.mika.MikaApp ?: return
        if (event.isPassword || app.appAccess.sensitiveUi || app.phone.smsLogin.privateLoginActive) {
            settingsWindow = null
            return
        }
        // Navigation evidence needs only the focused component, not a copy of the
        // framework event (which can contain text, notifications and parcelables).
        if (GuardedMainDisplay.guardedEpoch() != null) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && eventDisplayId == Display.DEFAULT_DISPLAY) {
                val pkg = com.wangzan101.mika.core.cloud.GeneralExploreBoundary.SETTINGS
                settingsWindow = if (event.packageName?.toString() == pkg && app.appAccess.current().denial(pkg) == null)
                    event.className?.toString()?.takeIf { it.length in 1..256 }?.let {
                        SettingsWindow(windowGeneration.get(), event.eventTime, event.windowId, it)
                    } else null
            }
            return
        }
        settingsWindow = null
        // A notification parcel can carry secondary fields not represented by
        // event.text. Do not clone or relay it, even to the legacy teach path.
        if (DevPrivacyFence.enabled && (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED ||
                DevPrivacyFence.privateApp(event.packageName?.toString()) ||
                app.appAccess.current().classifications[event.packageName.toString()]?.category ==
                    com.wangzan101.mika.core.device.access.AppCategory.Finance ||
                DevPrivacyFence.sensitive(event.contentDescription) || DevPrivacyFence.sensitive(event.beforeText) ||
                event.text.any(DevPrivacyFence::sensitive))) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && splash != null && eventDisplayId == Display.DEFAULT_DISPLAY) splash?.onWindowState()
        // Do not copy local consent fields or privately filled code events into teaching/observers.
        val pkg = event.packageName?.toString()
        if (app.phone.smsLogin.isPrivate(pkg) || app.appAccess.current().denial(pkg) != null) return
        app.runningCalls?.onCallerLabelEvent(this, event)
        if (app.teachReady && app.teach.wantsEvents()) {
            val displayId = displayOf(event)
            if (displayId != Display.INVALID_DISPLAY) {
                com.wangzan101.mika.teach.TeachEvents.capture(event, displayId)?.let(app.teach::offer)
            }
        }
        if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED && notifications.subscriptionCount.value > 0) {
            val notification = event.parcelableData as? Notification
            val title = notification?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            val body = notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            val text = listOfNotNull(title, body).joinToString(" ").ifBlank { event.text.joinToString(" ") }
            notifications.tryEmit(ScreenEvent("notification", event.packageName?.toString(), text.take(2_000)))
        }
        // 没人订阅就不复制、不查屏号,事件很密
        if (events.subscriptionCount.value == 0) return
        val displayId = displayOf(event)
        if (displayId == Display.INVALID_DISPLAY) return
        // API 33 以下系统会在回调返回后回收事件对象,订阅方异步读取前先复制一份
        val copy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) AccessibilityEvent(event) else @Suppress("DEPRECATION") AccessibilityEvent.obtain(event)
        events.tryEmit(DisplayEvent(displayId, copy))
    }

    override fun onInterrupt() = Unit

    /** 指定屏上的窗口;该屏没有窗口(或不存在)时为空列表。 */
    fun windowsOn(displayId: Int): List<AccessibilityWindowInfo> {
        val service = instance.value ?: return emptyList()
        // getWindowsOnAllDisplays 是安卓 11 起才有的;更早的系统只有主屏那一份 getWindows。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return service.windowsOnAllDisplays[displayId].orEmpty()
        if (displayId != Display.DEFAULT_DISPLAY) return emptyList()
        @Suppress("DEPRECATION")
        val main = service.windows
        return main.orEmpty()
    }

    /** 在指定屏上沿 [path] 做一次单指手势;完成返回 true,被取消或无法下发返回 false(系统迟迟不回音时也按 true,见 [dispatch])。 */
    suspend fun gesture(displayId: Int, path: Path, durationMs: Long): Boolean {
        return gesture(displayId, listOf(path), durationMs)
    }

    suspend fun gesture(displayId: Int, paths: List<Path>, durationMs: Long): Boolean =
        dispatch(displayId, paths.map { GestureDescription.StrokeDescription(it, 0, durationMs.coerceAtLeast(1)) })

    /** 在同一点上连点 [count] 下(一次手势里先后几笔):每下按住 [holdMs],两下之间隔 [gapMs]。 */
    suspend fun taps(displayId: Int, x: Float, y: Float, count: Int, holdMs: Long, gapMs: Long): Boolean {
        val at = Path().apply { moveTo(x, y) }
        return dispatch(displayId, (0 until count).map { i -> GestureDescription.StrokeDescription(at, i * (holdMs + gapMs), holdMs.coerceAtLeast(1)) })
    }

    /** 多指并发手势穿透通道（供云端 Plan V2 已持有 GuardedMainDisplay 租约时调用，支持多组独立 startTime/duration 路径及副屏 displayId）。 */
    suspend fun dispatchStrokes(displayId: Int, strokes: List<GestureDescription.StrokeDescription>): Boolean =
        dispatch(displayId, strokes, allowGuarded = true)

    private suspend fun dispatch(
        displayId: Int,
        strokes: List<GestureDescription.StrokeDescription>,
        allowGuarded: Boolean = false,
    ): Boolean {
        val service = instance.value ?: return false
        val expectedEpoch = if (allowGuarded) {
            GuardedMainDisplay.guardedEpoch() ?: GuardedMainDisplay.standaloneEpoch() ?: return false
        } else {
            GuardedMainDisplay.standaloneEpoch() ?: return false
        }
        fun epochStillValid(): Boolean = if (allowGuarded) {
            (GuardedMainDisplay.guardedEpoch() ?: GuardedMainDisplay.standaloneEpoch()) == expectedEpoch
        } else {
            GuardedMainDisplay.standaloneEpoch() == expectedEpoch
        }
        // 手势指定屏要 Android 11;更早只能在主屏上做
        val builder = GestureDescription.Builder()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) builder.setDisplayId(displayId)
        else if (displayId != Display.DEFAULT_DISPLAY) return false
        val gesture = builder
            .apply { strokes.forEach(::addStroke) }
            .build()
        suspend fun send(): Boolean {
            // 系统不保证一定回音(手势下发后服务被重新绑定、目标那块虚拟屏没了):等过整段手势加一段余量就按已下发处理,
            // 成没成由动作后核对看画面;不按失败,失败会让调用方换通道再注入一次
            val waitMs = gestureResultWaitMs(strokes.map { it.startTime to it.duration })
            val result = awaitSystemCallback(waitMs) { done ->
                val callback = object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription) { done(true) }

                    override fun onCancelled(gestureDescription: GestureDescription) { done(false) }
                }
                if (instance.value !== service || !epochStillValid() ||
                    !service.dispatchGesture(gesture, callback, null)) done(false)
            }
            if (result != null) return result
            Log.w(TAG, "gesture result not reported within $waitMs ms; continuing as delivered")
            return true
        }
        // 注入是在用户屏幕上操作别的 App,不是操作 Mika 自己的浮层;所有单点、双击和拖动统一隔离
        return service.overlayHost?.passInjectedGesturesThrough { send() } ?: send()
    }

    /** 截一张用户屏幕(主屏)的结果:画面,或屏上有防截屏窗口,或截不到(错误码)。 */
    sealed interface MainShot {
        class Ok(val bitmap: Bitmap) : MainShot
        data object Secure : MainShot
        data class Failed(val code: Int) : MainShot
    }

    /**
     * 截一张主屏(用户看着的那块屏,包括 Mika 自己的浮层:要不要藏起来由调用方定)。系统限制两次截图至少隔一会儿,
     * 太快时等一秒再截一次。画面是软件位图(可以读像素、编码)。
     */
    suspend fun takeMainScreenshot(): MainShot {
        val first = screenshotOnce()
        if (first !is MainShot.Failed || first.code != ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) return first
        kotlinx.coroutines.delay(SCREENSHOT_INTERVAL_MS)
        return screenshotOnce()
    }

    private suspend fun screenshotOnce(): MainShot {
        return screenshotOnceFor(displayId = Display.DEFAULT_DISPLAY, windowId = null)
    }

    /** The OS window-only API rejects FLAG_SECURE without entering any secondary capture path. */
    internal suspend fun takeBoundWindowScreenshot(windowId: Int): MainShot =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            screenshotOnceFor(displayId = Display.INVALID_DISPLAY, windowId = windowId)
        else MainShot.Failed(ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)

    /**
     * Android 11–13 have no window capture API. The caller must first bind a single
     * full-screen app on the task's dedicated display. Never capture the physical screen here.
     */
    internal suspend fun takeBoundTaskDisplayScreenshot(displayId: Int): MainShot {
        if (Build.VERSION.SDK_INT !in Build.VERSION_CODES.R..Build.VERSION_CODES.TIRAMISU ||
            displayId <= Display.DEFAULT_DISPLAY) return MainShot.Failed(ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY)
        return try {
            screenshotOnceFor(displayId = displayId, windowId = null)
        } catch (_: SecurityException) {
            // A revoked capability or an OEM refusal is not permission to try another source.
            MainShot.Failed(ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS)
        }
    }

    private suspend fun screenshotOnceFor(displayId: Int, windowId: Int?): MainShot {
        val service = instance.value ?: return MainShot.Failed(ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS)
        val epoch = GuardedMainDisplay.standaloneEpoch() ?: return MainShot.Secure
        fun allowed(): Boolean {
            val app = service.application as? com.wangzan101.mika.MikaApp ?: return false
            return service === this && instance.value === service && epoch == GuardedMainDisplay.standaloneEpoch() &&
                !app.appAccess.sensitiveUi && !app.phone.smsLogin.privateLoginActive
        }
        if (!allowed()) return MainShot.Secure
        // takeScreenshot 是安卓 11 起才有的;更早的系统当作截不到,不让胶囊的截屏路径崩掉。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return MainShot.Failed(ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)
        // 系统不保证一定回音:过了余量就按截不到处理
        val shot = awaitSystemCallback<MainShot>(SYSTEM_CALLBACK_GRACE_MS,
            onUndelivered = { (it as? MainShot.Ok)?.bitmap?.recycle() },
        ) { done ->
            val callback = object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    if (!allowed()) {
                        result.hardwareBuffer.close()
                        done(MainShot.Secure)
                        return
                    }
                    val bitmap = runCatching {
                        result.hardwareBuffer.use { buffer ->
                            val hw = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) ?: return@runCatching null
                            try { hw.copy(Bitmap.Config.ARGB_8888, false) }
                            finally { hw.recycle() }
                        }
                    }.getOrNull()
                    val shot: MainShot = bitmap?.let(MainShot::Ok) ?: MainShot.Failed(ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)
                    // 已经不等了(过了时限)才到的画面没人用,马上还回去
                    if (!done(shot)) (shot as? MainShot.Ok)?.bitmap?.recycle()
                }

                override fun onFailure(errorCode: Int) {
                    // 屏上有防截屏窗口:安卓 14 起有专门的错误码;更早的系统截出来是黑的,由调用方看画面判断
                    val secure = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && errorCode == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW
                    done(if (secure) MainShot.Secure else MainShot.Failed(errorCode))
                }
            }
            if (!allowed()) {
                done(MainShot.Secure)
            } else if (windowId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                service.takeScreenshotOfWindow(windowId, service.mainExecutor, callback)
            } else if (windowId == null) {
                service.takeScreenshot(displayId, service.mainExecutor, callback)
            } else {
                done(MainShot.Failed(ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR))
            }
        }
        if (!allowed()) {
            (shot as? MainShot.Ok)?.bitmap?.recycle()
            return MainShot.Secure
        }
        if (shot != null) return shot
        Log.w(TAG, "screenshot result not reported within $SYSTEM_CALLBACK_GRACE_MS ms")
        return MainShot.Failed(SHOT_TIMED_OUT)
    }

    /**
     * 发生在指定屏上的无障碍事件。通道跨实例保留,只有当前连接的服务发布事件。
     */
    fun eventsFor(displayId: Int): Flow<AccessibilityEvent> =
        events.filter { it.displayId == displayId }.map { it.event }

    fun notificationEvents(): Flow<ScreenEvent> = notifications

    /** 窗口变了的信号(见 [windowChanges]);通道跨服务实例保留。 */
    fun windowChanges(): Flow<Unit> = windowChanges

    /**
     * 事件所在的屏。API 33 起事件自带屏号;更早的系统按事件的窗口号去各屏窗口里找,
     * 找不到(如没有窗口号的通知类事件)就丢弃。
     */
    private fun eventGeometry(id:Int): VisualWindowEvents.Geometry? {
        if(id<0) return null
        return runCatching {
            val all=windowsOn(Display.DEFAULT_DISPLAY)
            try {
                val w=all.singleOrNull { it.id==id } ?: return null
                val type=when(w.type) {
                    AccessibilityWindowInfo.TYPE_APPLICATION -> VisualWindowEvents.Type.APP
                    AccessibilityWindowInfo.TYPE_INPUT_METHOD -> VisualWindowEvents.Type.IME
                    AccessibilityWindowInfo.TYPE_SYSTEM -> VisualWindowEvents.Type.SYSTEM
                    AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> VisualWindowEvents.Type.ACCESSIBILITY_OVERLAY
                    else -> VisualWindowEvents.Type.OTHER
                }
                val passive=!w.isFocused && !w.isActive && !w.isInPictureInPictureMode &&
                    (type!=VisualWindowEvents.Type.SYSTEM ||
                        com.wangzan101.mika.cloud.V33VisualWindow.geometrySystemBar(packageManager,w))
                val box=android.graphics.Rect().also(w::getBoundsInScreen)
                val island=passive && type==VisualWindowEvents.Type.ACCESSIBILITY_OVERLAY &&
                    w.title.contentEquals(VisualWindowEvents.ISLAND_TITLE) && run {
                        val root=w.root
                        try {
                            root!=null && root.windowId==id && root.packageName?.toString()==packageName &&
                                !root.isPassword && !root.isEditable && !root.isFocused
                        } finally { root?.recycle() }
                    }
                VisualWindowEvents.Geometry(type,island,passive,
                    VisualWindowEvents.Box(box.left,box.top,box.right,box.bottom), ControlBorderWindow.proof(w))
            } finally { all.forEach { it.recycle() } }
        }.getOrNull()
    }

    private fun displayOf(event: AccessibilityEvent): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return event.displayId
        val windowId = event.windowId
        if (windowId == -1) return Display.INVALID_DISPLAY
        // 安卓 11 起才有「各屏的窗口」;更早的系统只有主屏一份,只在主屏里找。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            @Suppress("DEPRECATION")
            val main = windows
            return if (main.any { it.id == windowId }) Display.DEFAULT_DISPLAY else Display.INVALID_DISPLAY
        }
        val all = windowsOnAllDisplays
        for (i in 0 until all.size()) {
            if (all.valueAt(i).any { it.id == windowId }) return all.keyAt(i)
        }
        return Display.INVALID_DISPLAY
    }

    companion object {
        private const val EVENT_BUFFER = 64
        /** 两次截图之间系统要求的间隔(安卓原版是一秒)。 */
        private const val SCREENSHOT_INTERVAL_MS = 1_000L
        /** 等不到截图结果时用的码:系统没有超时错误码,和它自己的错误码分开,日志里看得出是没回音。 */
        private const val SHOT_TIMED_OUT = -1

        // 保持热流:调用方用 UNDISPATCHED 先订阅再操作,不要因服务切换引入异步订阅窗口。
        // 事件只作观察用,订阅方处理不过来时丢最旧的,不阻塞系统回调
        private val events = MutableSharedFlow<DisplayEvent>(
            extraBufferCapacity = EVENT_BUFFER,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        /** 窗口变了(加上、拿掉、挪动,包括输入法弹出收起):只是个信号,订阅方自己去读窗口。 */
        private val windowChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        private val windowGeneration = java.util.concurrent.atomic.AtomicLong()
        private val lastEventUptimeByDisplay = java.util.concurrent.ConcurrentHashMap<Int, Long>()

        /** 窗口每加上、拿掉、换页一次就加一(任何屏上的都算);只用来判断「窗口自上次以来变没变」,值本身没有含义。 */
        private val visualWindowEvents = VisualWindowEvents()

        fun windowGeneration(): Long = windowGeneration.get()
        internal fun visualWindowChange(from:Long,to:Long,own:Set<Int>,bars:Set<Int>,target:Int?=null,
                                        crop:VisualWindowEvents.Box?=null,
                                        diagnostic:((VisualWindowEvents.Diagnostic)->Unit)?=null,
                                        border:VisualWindowEvents.Border?=null) =
            synchronized(visualWindowEvents) {
                visualWindowEvents.check(from,to,own,bars,target,crop,
                    AccessibilityEvent.WINDOWS_CHANGE_BOUNDS or AccessibilityEvent.WINDOWS_CHANGE_LAYER,diagnostic,border)
            }

        /** 指定屏幕上最近一次无障碍界面事件的 uptimeMillis；尚未记录过返回 0L。 */
        fun lastEventUptimeMs(displayId: Int): Long = lastEventUptimeByDisplay[displayId] ?: 0L

        /** 主屏上用户动过手的次数(点击、长按、滚动、改字、触摸开始);不留事件内容,只数次数。 */
        private val mainInteractions = java.util.concurrent.atomic.AtomicLong()
        private val MAIN_INTERACTIONS = setOf(
            AccessibilityEvent.TYPE_VIEW_CLICKED, AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED, AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_START,
        )

        /** 主屏交互的当前计数;只用来判断「自上次以来用户动没动过主屏」,值本身没有含义。 */
        fun mainInteractionCount(): Long = mainInteractions.get()

        private val MAIN_TAPS = setOf(
            AccessibilityEvent.TYPE_VIEW_CLICKED, AccessibilityEvent.TYPE_VIEW_LONG_CLICKED, AccessibilityEvent.TYPE_TOUCH_INTERACTION_START,
        )

        /** 用户最近一次在主屏上点别的 App(不含 Mika 自己的浮层)的时刻(uptime 毫秒);没点过为 0。 */
        @Volatile var lastMainTapAt = 0L
            private set
        private val notifications = MutableSharedFlow<ScreenEvent>(
            extraBufferCapacity = EVENT_BUFFER,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

        private const val TAG = "MikaA11y"
        private val _instance = MutableStateFlow<ScreenAccessibility?>(null)
        /** 已连接的服务实例;服务未开启或已断开时为 null。 */
        val instance: StateFlow<ScreenAccessibility?> = _instance.asStateFlow()
    }
}
