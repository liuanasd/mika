package com.wangzan101.mika.cap.phone.a11y

import com.wangzan101.mika.core.tool.StepTimer
import com.wangzan101.mika.DevPrivacyFence
import com.wangzan101.mika.core.device.access.AppCategory
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.wangzan101.mika.core.cap.phone.GesturePacing
import com.wangzan101.mika.core.cap.phone.TypingPacing
import com.wangzan101.mika.core.screen.uistate.ActionResult
import com.wangzan101.mika.media.ShareableFile
import com.wangzan101.mika.core.screen.uistate.APP_IN_USE_BY_OTHER_TASK
import com.wangzan101.mika.core.screen.uistate.AppWait
import com.wangzan101.mika.core.screen.uistate.AppCopy
import com.wangzan101.mika.core.screen.uistate.AppProfiles
import com.wangzan101.mika.core.screen.uistate.LaunchChoice
import com.wangzan101.mika.core.screen.uistate.LaunchChooser
import com.wangzan101.mika.core.screen.uistate.OpenedElsewhere
import com.wangzan101.mika.core.screen.uistate.ScreenCheck
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import com.wangzan101.mika.core.screen.uistate.ScreenEvent
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.VisibleTextLine
import com.wangzan101.mika.core.screen.uistate.SystemCommandResult
import com.wangzan101.mika.core.screen.uistate.SystemAction
import com.wangzan101.mika.core.screen.uistate.SystemActionResult
import com.wangzan101.mika.core.screen.uistate.WheelOutcome
import com.wangzan101.mika.core.screen.visual.FrameGrid
import com.wangzan101.mika.core.screen.uistate.Verification
import com.wangzan101.mika.cap.phone.display.FrameMath
import com.wangzan101.mika.cap.phone.display.LazyAgentDisplay
import com.wangzan101.mika.shell.IMikaShell
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.Lock
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.min

/**
 * [ScreenPort] 的安卓实现:读 Agent 虚拟屏的无障碍窗口,在这块屏上操作。
 * 每个动作之后等界面安静下来,用控件树指纹(辅以画面)核实有没有生效,并检查前台是否被别的 App 切走。
 * 虚拟屏用到时才建(第一次 launch_app,或系统命令、事件工具):没建之前读屏是一块空屏,其余动作失败 [NO_APP_OPEN],这些动作自己不会去建屏。
 * 屏建好不等于打开过 App:只跑系统命令的任务屏上是空的。
 */
class AndroidScreen(
    internal val a11y: ScreenAccessibility,
    internal val shell: IMikaShell,
    internal val display: LazyAgentDisplay,
    /** 剪贴板暂时换成 Mika 的文字时为 true,还原后为 false;任务服务据此记下,进程意外结束后下次启动还原。 */
    internal val clipHeld: (Boolean) -> Unit = {},
    /** 剪贴板是全局的:几个任务同时跑时粘贴兜底共用一把锁。 */
    internal val clipLock: Lock = ReentrantLock(),
    /** 并行任务时为 true:打开 App 前先查它是不是正在 Mika 的另一块屏上给别的任务用。 */
    internal val checkOtherTasks: Boolean = false,
    /** 并行任务时替本任务占下这个包;别的任务已占着(且还在用)时返回 false。 */
    internal val reserve: (String) -> Boolean = { true },
    /** 同 [reserve],占的是装在另一份用户(用户编号)里的那份:和本来那份分开占,两个任务能各用一份。 */
    internal val reserveCopy: (String, Int) -> Boolean = { _, _ -> true },
    /** 换剪贴板成功后交出用户原来的文字和 Mika 放进去的文字,供加密留底(进程被杀后据此还原)。 */
    internal val clipSaved: (original: String, ours: String) -> Unit = { _, _ -> },
    /** App 此刻在用户手上(接管中):这时主屏上开出什么都是用户的事,不去挪。 */
    internal val handedOver: () -> Boolean = { false },
    /** 手势的节奏:落指前的停顿、按住时长、落点偏差、滑动的弧线和快慢(见 [GesturePacing])。 */
    internal val pacing: GesturePacing = GesturePacing.human(),
    /** 按当前前台包名决定是否优先走真人触摸/滑动手势(而非无障碍 ACTION_CLICK/ACTION_SCROLL_FORWARD), 避免触发高风控 App 的零触摸机器人检测。 */
    internal val preferTouchGesture: (String?) -> Boolean = { false },
    /** 按当前前台包名解析对应的手势节奏: 预置 careful(HUMAN) App 在全局 FAST 下仍保持真人按压与落指节奏。 */
    internal val gesturePacingFor: (String?) -> GesturePacing = { pacing },
    /** 在这个包名的 App 里打字的节奏(见 [TypingPacing]);默认一次写入全文。 */
    internal val typing: (String?) -> TypingPacing = { TypingPacing.Instant },
    /** 发出启动之前:要开的是 [packageName](装在 [user] 那份用户里的;null 为本来那份)。任务服务据此先静上,开头就没声。 */
    internal val beforeOpen: (packageName: String, user: Int?) -> Unit = { _, _ -> },
    /** 启动被拒、没开出来:撤回 [beforeOpen] 提前做的。 */
    internal val notOpened: (packageName: String, user: Int?) -> Unit = { _, _ -> },
    override val appAccess: com.wangzan101.mika.core.device.access.AppAccessPolicy = com.wangzan101.mika.core.device.access.AppAccessPolicy.ALLOW,
    /** 把工作区里的音频变成可分享的 content URI;为空时这个屏不支持音频分享。 */
    internal val shareAudioFile: (suspend (path: String) -> ShareableFile?)? = null,
    /** 把工作区里的图片变成可分享的 content URI;为空时这个屏不支持图片分享。 */
    internal val shareImageFile: (suspend (path: String) -> ShareableFile?)? = null,
    /** 把工作区里的视频变成可分享的 content URI;为空时这个屏不支持视频分享。 */
    internal val shareVideoFile: (suspend (path: String) -> ShareableFile?)? = null,
    /** 主屏幕直控模式: 直接操控物理主屏(Display.DEFAULT_DISPLAY),而非后台虚拟屏。 */
    @Volatile internal var mainScreenMode: Boolean = false,
    /** 主屏幕直控模式启动前将 Aura 自身退到后台并确认主屏就绪。 */
    internal val moveAuraToBackground: (suspend () -> Unit)? = null,
    /** 虚拟副屏持续白屏/黑屏且重试无效时回调(弹出顶部切换主屏提示)。 */
    internal val onVirtualDisplayBlank: ((packageName: String) -> Unit)? = null,
    /** 虚拟副屏成功渲染非空白内容时回调（清除过期的白屏提示）。 */
    internal val onVirtualDisplayRendered: (() -> Unit)? = null,
    /** 主屏幕实时物理宽高读取回调(支持智能分辨率/旋转同步)。 */
    internal val mainScreenMetricsProvider: (() -> Pair<Int, Int>)? = null,
    /** 执行屏幕切换（主屏 ↔ 后台虚拟副屏）后同步通知运行宿主与顶部灵动岛。 */
    internal val onScreenModeChanged: (Boolean) -> Unit = {},
    /** 并行任务时:按占用登记,本任务此刻能不能占这个包([user] 那份;null 为本来那份)。只查不占。 */
    internal val appFree: (packageName: String, user: Int?) -> Boolean = { _, _ -> true },
    /**
     * 并行任务时:等别的任务放开这个包,最多那么久;[free] 是完整的判断(别的屏上没有它、登记里也没人占)。
     * 任务服务据此登记「谁在等谁」、认出互相等,等的时候界面写「等另一个任务用完某 App」。
     */
    internal val awaitApp: suspend (packageName: String, user: Int?, timeoutMs: Long, free: suspend () -> Boolean) -> AppWait =
        { _, _, _, _ -> AppWait.Unsupported },
) : ScreenPort {
    /** 屏还没建时为 -1;主屏模式下为 [Display.DEFAULT_DISPLAY]。 */
    internal val displayId get() = if (mainScreenMode) Display.DEFAULT_DISPLAY else (display.current?.displayId ?: -1)
    /** 屏已经建好(主屏模式下要求当前物理宽高有效)。 */
    internal val hasDisplay get() = if (mainScreenMode) (screenWidth > 0 && screenHeight > 0) else (display.current != null)
    internal val screenWidth get() = if (mainScreenMode) (mainScreenMetricsProvider?.invoke()?.first ?: OverlayExclusion.mainDisplaySize(a11y).first) else (display.current?.width ?: display.width)
    internal val screenHeight get() = if (mainScreenMode) (mainScreenMetricsProvider?.invoke()?.second ?: OverlayExclusion.mainDisplaySize(a11y).second) else (display.current?.height ?: display.height)
    internal val ids = NodeIds()

    /** 最近一次 launch_app 成功打开的包,用于判断是否被切走。 */
    @Volatile internal var targetPackage: String? = null

    /** 当前虚拟屏前台包名(读不到窗口时退回 [targetPackage])。 */
    internal fun activePackage(): String? = runCatching { ScreenReader.topPackage(windows()) }.getOrNull() ?: targetPackage

    /** 当前前台 App 是否优先走真实触摸/滑动手势而非合成的 ACTION_CLICK/ACTION_SCROLL_FORWARD。 */
    internal fun prefersTouchGesture(): Boolean = preferTouchGesture(activePackage())

    /** 当前前台 App 实际使用的手势节奏。 */
    internal fun currentGesturePacing(): GesturePacing = gesturePacingFor(activePackage())

    /** 任务最近一次开始改动屏幕的动作的时刻(uptime 毫秒);用来分清屏上新冒出来的 App 是任务打开的还是用户点开的。 */
    @Volatile var agentActAt = 0L

    /**
     * Mika 屏上最上面换成了 [t],是不是用户在主屏上点开的(点了通知、桌面图标):用户这一下点在任务上一个动作之后、就在刚才,
     * 冒出来的又不是任务正在用的 App、不是从它那里挪回来的、也不是 Mika 自己。这种 App 该开在用户的主屏上(见 [sendToMain])。
     */
    fun openedByUser(t: TargetApp): Boolean {
        val tap = ScreenAccessibility.lastMainTapAt
        if (tap == 0L || tap < agentActAt || SystemClock.uptimeMillis() - tap > USER_OPEN_WINDOW_MS) return false
        val target = _target.value
        return t.packageName != a11y.packageName && t.packageName != targetPackage && t.packageName != target?.packageName &&
            t.taskId != target?.taskId && t.taskId !in spill.adopted
    }

    /** 把用户点开、却落在 Mika 屏上的 App 挪回用户主屏;挪成了返回 true。 */
    fun sendToMain(t: TargetApp): Boolean = t.taskId >= 0 && runCatching { shell.moveTask(t.taskId, Display.DEFAULT_DISPLAY) }.getOrDefault(false)

    /** 最近一次打开 App 时系统问「打开哪一个」的那个窗口所在的包:它在前台不算被切走。 */
    @Volatile internal var chooserPackage: String? = null

    /**
     * Agent 正在用的 App 及其任务编号(打开时不在最上面则为 -1);任务服务据此静音、监视是否被挪走。
     * [userId] 是那个任务所属的用户(装了两份时分得出是哪一份);读不到为 -1。
     */
    data class TargetApp(val packageName: String, val taskId: Int, val userId: Int = -1)

    internal val _target = MutableStateFlow<TargetApp?>(null)
    val target: StateFlow<TargetApp?> = _target.asStateFlow()

    internal val systemPickers: Set<String> by lazy { SystemPickers.resolve(a11y.packageManager) }

    /** 系统设置所在的包(按 Settings.ACTION_SETTINGS 解析):目标 App 在自己任务里打开的设置页不算被切走。 */
    internal val settingsPackage: String? by lazy { SystemPickers.settingsPackage(a11y.packageManager) }

    // ---------- 读屏 / 截图 / 事件 ----------

    /** 读屏 / 截图 / 事件的子对象,见 [ScreenCapture]。 */
    internal val capture = ScreenCapture(this)
    private val iconDetector by lazy { com.wangzan101.mika.cap.phone.vision.IconBoxDetector(a11y.applicationContext) }

    internal fun windows() = capture.windows()
    internal fun read() = capture.read()
    internal fun treeHash() = capture.treeHash()

    suspend fun accessPackages(): List<String?> = capture.accessPackages()
    suspend fun ensureDisplay() { capture.ensureDisplay() }

    // 读屏、截图、认字的耗时记进这一步的计时(见 StepTimer;等界面里的不另记)
    override suspend fun snapshot(): ScreenSnapshot = StepTimer.measure(StepTimer.Part.Read) { capture.snapshot() }
    override suspend fun peek(): ScreenSnapshot = StepTimer.measure(StepTimer.Part.Read) { capture.peek() }
    internal suspend fun smsSnapshot(register: Boolean): ScreenSnapshot = capture.smsSnapshot(register)
    internal fun foregroundTaskPackage(): String? = capture.foregroundTaskPackage()
    fun foregroundApps(): Flow<TargetApp> = capture.foregroundApps()
    override suspend fun screenshotPng(): ByteArray? = StepTimer.measure(StepTimer.Part.Shot) { capture.screenshotPng() }
    override suspend fun screenshotForExternalModel(expected: ScreenSnapshot): ByteArray? = capture.externalSafeFrame(expected)
    internal fun frameServable(): Boolean = capture.frameServable()
    internal suspend fun awaitFrameAfter(startedAt: Long) = capture.awaitFrameAfter(startedAt)
    override suspend fun readVisibleText(): List<VisibleTextLine>? = StepTimer.measure(StepTimer.Part.Ocr) { capture.readVisibleText() }
    override suspend fun frameGrid(): FrameGrid? = capture.frameGrid()
    override suspend fun detectIconBoxes(png: ByteArray?): List<com.wangzan101.mika.core.screen.vision.IconBox> {
        val bytes = png ?: screenshotPng() ?: return emptyList()
        return iconDetector.detect(bytes)
    }
    override suspend fun annotateSomImage(
        png: ByteArray,
        boxes: List<com.wangzan101.mika.core.screen.vision.SomBox>,
    ): ByteArray = withContext(Dispatchers.Default) {
        com.wangzan101.mika.cap.phone.vision.SomBitmapRenderer.annotateBytes(png, boxes)
    }
    private val splash = SplashScan(this)
    override suspend fun skipScan(thorough: Boolean, ids: List<String>): com.wangzan101.mika.core.screen.uistate.SkipScan? = splash.scan(thorough, ids)
    override val splashMemory: com.wangzan101.mika.core.screen.uistate.SplashMemory get() = SplashButtons.of(a11y)
    override suspend fun clickSkip(key: Int): Boolean = taskSurfaceAllowed() && splash.click(key)
    override suspend fun pageContent(cap: Int): Int? = splash.content(cap)
    override suspend fun tapSkip(x: Int, y: Int): Boolean = withContext(Dispatchers.IO) { hasDisplay && taskSurfaceAllowed() && tapAt(x, y) }
    override fun uiChanges(): Flow<Unit> = kotlinx.coroutines.flow.flow {
        if (hasDisplay) emitAll(a11y.eventsFor(displayId).filter { it.eventType and IGNORED_EVENTS == 0 }.map { })
    }
    override suspend fun checkScreen(): ScreenCheck = capture.checkScreen()
    override suspend fun waitStable(timeoutMs: Long): Boolean = capture.waitStable(timeoutMs)
    override suspend fun awaitChange(timeoutMs: Long): Boolean = capture.awaitChange(timeoutMs)
    override suspend fun waitFor(condition: String, value: String?, timeoutMs: Long): Boolean = capture.waitFor(condition, value, timeoutMs)
    internal fun containsText(node: com.wangzan101.mika.core.screen.uistate.UiTreeNode, text: String): Boolean = capture.containsText(node, text)
    override suspend fun nextEvent(kind: String, packageName: String?, timeoutMs: Long): ScreenEvent? = capture.nextEvent(kind, packageName, timeoutMs)
    override suspend fun watchEvents(kind: String, packageName: String?, durationMs: Long, maxEvents: Int): List<ScreenEvent> = capture.watchEvents(kind, packageName, durationMs, maxEvents)


    /** 最近一次启动开始的单调时钟时刻（纳秒），与虚拟屏生产者的帧时间戳比较。 */
    @Volatile internal var frameGuardSince: Long? = null


    // ---------- 动作 ----------

    /** 点 / 滑 / 滚 / 返回等动作,见 [ScreenActions]。 */
    internal val actions = ScreenActions(this)

    override suspend fun systemCommand(command: String): SystemCommandResult? = actions.systemCommand(command)
    override suspend fun tapRef(ref: String, snapshotId: String): ActionResult = actions.tapRef(ref, snapshotId)
    override suspend fun tapXY(x: Int, y: Int): ActionResult = actions.tapXY(x, y)
    override suspend fun doubleTapRef(ref: String, snapshotId: String): ActionResult = actions.doubleTapRef(ref, snapshotId)
    override suspend fun doubleTapXY(x: Int, y: Int): ActionResult = actions.doubleTapXY(x, y)
    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): ActionResult = actions.swipe(x1, y1, x2, y2, durationMs)
    override suspend fun gesture(paths: List<List<Pair<Int, Int>>>, durationMs: Long): ActionResult = actions.gesture(paths, durationMs)
    override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean): ActionResult = actions.scroll(ref, snapshotId, down)
    override suspend fun idleScroll(fraction: Double): Boolean = actions.idleScroll(fraction)
    override suspend fun back(): ActionResult = actions.back()
    override suspend fun pressKey(keyCode: Int): ActionResult = actions.pressKey(keyCode)


    /** 打字 / 粘贴 / 清空,见 [TextInput]。 */
    internal val textInput = TextInput(this)

    override suspend fun typeText(ref: String?, snapshotId: String?, text: String): ActionResult = textInput.typeText(ref, snapshotId, text)

    override suspend fun clearText(ref: String?, snapshotId: String?): ActionResult = textInput.clearText(ref, snapshotId)

    override suspend fun typeAt(x: Int, y: Int, text: String): ActionResult = textInput.typeAt(x, y, text)

    override suspend fun clearAt(x: Int, y: Int): ActionResult = textInput.clearAt(x, y)

    fun keyboardUp(): Boolean = textInput.keyboardUp()


    /** 短信登录,见 [SmsLogin]。 */
    internal val smsLogin = SmsLogin(this)

    suspend fun prepareSmsLogin(p: com.wangzan101.mika.core.cap.phone.sms.SmsLoginProfile, authorize: (() -> Boolean) -> Boolean): Boolean = smsLogin.prepareSmsLogin(p, authorize)
    suspend fun submitSmsLogin(p: com.wangzan101.mika.core.cap.phone.sms.SmsLoginProfile, code: CharArray, authorize: (() -> Boolean) -> Boolean): Boolean = smsLogin.submitSmsLogin(p, code, authorize)
    suspend fun smsLoginOutcome(p: com.wangzan101.mika.core.cap.phone.sms.SmsLoginProfile, code: CharArray): com.wangzan101.mika.core.cap.phone.sms.SmsLoginOutcome = smsLogin.smsLoginOutcome(p, code)
    suspend fun fillSmsLoginCode(p: com.wangzan101.mika.core.cap.phone.sms.SmsLoginProfile, code: CharArray, authorize: (() -> Boolean) -> Boolean): Boolean = smsLogin.fillSmsLoginCode(p, code, authorize)
    suspend fun requestSmsLoginCode(p: com.wangzan101.mika.core.cap.phone.sms.SmsLoginProfile, authorize: (() -> Boolean) -> Boolean): Boolean = smsLogin.requestSmsLoginCode(p, authorize)


    /**
     * 启动到虚拟屏;[cold] 时先结束进程,回到 App 的初始页面。用户正在主屏用这个 App 时不启动也不结束它,
     * 稍等后重试,仍不行就交给 Agent 去暂停或请用户接管。虚拟屏在这里第一次用到时才建。
     */
    // ---------- 打开 / 分享 / 链接 ----------

    /** 打开 App / 分享 / 链接,见 [AppOpening]。 */
    internal val opening = AppOpening(this)

    override suspend fun openApp(packageName: String, cold: Boolean): ActionResult = opening.openApp(packageName, cold)
    private val handoff = UserAppHandoff(this)
    override suspend fun takeUserApp(expectedPackage: String?): ActionResult = handoff.adopt(expectedPackage)
    override suspend fun presentToUser(): ActionResult = handoff.present()

    override val screenMode: String get() = if (mainScreenMode) "main" else "virtual"

    internal fun releaseCaptureCache() = capture.invalidateMainFrameCache()

    /** 用户手动接管交回后强制失效旧截屏与旧节点编号缓存，保证下一轮先观测最新真实屏幕。 */
    fun invalidateAfterUserTakeover() {
        capture.invalidateMainFrameCache()
        ids.clear()
        focusGuard.reset()
    }

    override suspend fun switchScreen(toMainScreen: Boolean, carryCurrentApp: Boolean): ActionResult = withContext(Dispatchers.IO) {
        if (mainScreenMode == toMainScreen) {
            return@withContext ActionResult.Ok(
                changed = false,
                hint = "Already running on ${if (toMainScreen) "physical main screen" else "background virtual display"}.",
            )
        }
        val activePkg = activePackage()?.takeIf { it != a11y.packageName && it != "com.android.systemui" }
        val prevTaskId = _target.value?.taskId ?: -1
        capture.invalidateMainFrameCache()
        if (toMainScreen) {
            mainScreenMode = true
            // 先清空虚拟屏目标监听，避免把主动切到主屏的 moveTask 误判成用户切走任务
            _target.value = null
            onScreenModeChanged(true)
            moveAuraToBackground?.invoke()
            var carried = false
            if (carryCurrentApp && activePkg != null) {
                val moved = prevTaskId >= 0 && runCatching { shell.moveTask(prevTaskId, Display.DEFAULT_DISPLAY) }.getOrDefault(false)
                if (moved) {
                    carried = true
                    delay(350L)
                    waitStable(SETTLE_CAP_MS)
                    val topTid = runCatching { shell.topTaskId(Display.DEFAULT_DISPLAY) }.getOrDefault(prevTaskId)
                    targetPackage = activePkg
                    _target.value = TargetApp(activePkg, topTid, userOf(topTid))
                } else {
                    val launched = opening.openApp(activePkg, cold = false)
                    carried = launched is ActionResult.Ok
                }
            }
            val appNote = when {
                !carryCurrentApp || activePkg == null -> ""
                carried -> " Active app $activePkg is now on the physical main screen."
                else -> " Attempted to bring $activePkg to the physical main screen; call phone_launch_app if it is not foregrounded."
            }
            return@withContext ActionResult.Ok(
                changed = true,
                hint = "Switched to physical main screen (Display 0).$appNote Previous snapshot refs and coordinates are invalid; observe again before acting.",
            )
        }
        val vd = try {
            display.get()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext ActionResult.Failed("virtual_display_unavailable", e.message ?: "Could not acquire background virtual display.")
        }
        val mainTopTid = runCatching { shell.topTaskId(Display.DEFAULT_DISPLAY) }.getOrDefault(-1)
        val mainTopPkg = if (mainTopTid >= 0) runCatching { shell.packageOfTask(mainTopTid) }.getOrNull() else null
        mainScreenMode = false
        onScreenModeChanged(false)
        var carried = false
        if (carryCurrentApp && activePkg != null) {
            val tidToMove = if (mainTopPkg == activePkg && mainTopTid >= 0) mainTopTid else prevTaskId
            val moved = tidToMove >= 0 && runCatching { shell.moveTask(tidToMove, vd.displayId) }.getOrDefault(false)
            if (moved) {
                carried = true
                targetPackage = activePkg
                _target.value = TargetApp(activePkg, tidToMove, userOf(tidToMove))
                awaitContent()
            } else {
                val launched = opening.openApp(activePkg, cold = false)
                carried = launched is ActionResult.Ok
            }
        }
        val appNote = when {
            !carryCurrentApp || activePkg == null -> ""
            carried -> " Active app $activePkg moved to virtual display ${vd.displayId}."
            else -> " Could not move $activePkg automatically; call phone_launch_app if needed."
        }
        ActionResult.Ok(
            changed = true,
            hint = "Switched to background virtual display (display ${vd.displayId}); the user's physical main screen is free.$appNote Previous snapshot refs and coordinates are invalid; observe again before acting.",
        )
    }
    override suspend fun openAppCopy(packageName: String, userId: Int, cold: Boolean): ActionResult = opening.openAppCopy(packageName, userId, cold)
    override suspend fun awaitAppFree(packageName: String, userId: Int?, timeoutMs: Long): AppWait = opening.awaitAppFree(packageName, userId, timeoutMs)
    override suspend fun shareText(packageName: String, text: String): ActionResult = opening.shareText(packageName, text)
    override suspend fun shareAudio(packageName: String, path: String, text: String?): ActionResult = opening.shareAudio(packageName, path, text)
    override val canShareAudio: Boolean get() = opening.canShareAudio
    override suspend fun shareImage(packageName: String, path: String, text: String?): ActionResult = opening.shareImage(packageName, path, text)
    override val canShareImage: Boolean get() = opening.canShareImage
    override suspend fun shareVideo(packageName: String, path: String, text: String?): ActionResult = opening.shareVideo(packageName, path, text)
    override val canShareVideo: Boolean get() = opening.canShareVideo
    suspend fun openOwnPage(intent: Intent): ActionResult = opening.openOwnPage(intent)

    /** 打开链接 / 系统动作的子对象,见 [LinkAndSystemActions]。 */
    internal val links = LinkAndSystemActions(this)

    override suspend fun openLink(action: String?, uri: String?, packageName: String?): ActionResult = links.openLink(action, uri, packageName)

    /**
     * 有任务被挪回这块屏后,等它的窗口出现在无障碍窗口列表里再让 Agent 读屏;
     * 否则紧接着的 observe 可能读到一块空屏。等不到也返回,由 Agent 自己读屏判断。
     */
    suspend fun awaitContent(): Boolean = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext false
        val deadline = SystemClock.uptimeMillis() + LAUNCH_WAIT_MS
        while (ScreenReader.topPackage(windows()) == null && SystemClock.uptimeMillis() < deadline) delay(POLL_MS)
        waitStable(SETTLE_CAP_MS)
        ScreenReader.topPackage(windows()) != null
    }

    override suspend fun listApps(): List<Pair<String, String>> = withContext(Dispatchers.IO) { launchableApps(a11y.packageManager, a11y.packageName) }

    override suspend fun systemAction(action: SystemAction): SystemActionResult = links.systemAction(action)

    override suspend fun bulkCalendarInsert(events: List<SystemAction.AddCalendarEvent>): SystemActionResult =
        withContext(Dispatchers.IO) { CalendarBulkWriter.insert(a11y, events) }

    // ---------- 滚轮 ----------

    override suspend fun setWheel(ref: String, snapshotId: String, value: String): WheelOutcome = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext WheelOutcome(false, null, null, 0, "none", error = "no_app_open")
        if (!taskSurfaceAllowed()) return@withContext WheelOutcome(false, null, null, 0, "none", error = "app_access_protected")
        val (node, _) = resolve(ref, snapshotId) ?: return@withContext WheelOutcome(false, null, null, 0, "none", error = "ref_expired")
        val driver = WheelDriver(
            screenWidth, screenHeight,
            quiet = { q, cap -> withEventClock { it.awaitQuiet(q, cap) } },
            // 慢拖:按节奏走时末尾减速到停、松手不甩,免得转过头;慢拖拖不动时换成快快划一下
            drag = { points, slow -> drag(points, if (slow) WHEEL_DRAG_MS else WHEEL_SWIPE_MS, bow = false) },
            ocr = { readVisibleText() },
            imeShown = { textInput.imeBox() != null },
            back = { runCatching { shell.injectKey(displayId, KeyEvent.KEYCODE_BACK) }.getOrDefault(false) },
        )
        driver.set(node, value)
    }

    // ---------- 打开哪一个 ----------

    /** 最上面一个读得到的窗口(不论类型:系统的选择框有的是应用窗口,有的是系统窗口)所在的包。 */
    internal fun topWindowPackage(): String? =
        ScreenReader.contentWindows(windows()).firstNotNullOfOrNull { it.root?.packageName?.toString() }

    /**
     * 打开 [packageName] 后系统在问打开哪一个:最上面换成了别的系统包的窗口([before] 是打开前最上面的),窗口里的选项提到这个 App 的名字。
     * 不是为 null。只认系统包:别的 App 的窗口提到这个名字不算。
     */
    internal fun chooserOf(packageName: String, before: String?): LaunchChoice? {
        val w = ScreenReader.contentWindows(windows()).firstOrNull { it.root != null } ?: return null
        val pkg = w.root?.packageName?.toString() ?: return null
        if (pkg == packageName || pkg == before || !isSystemPackage(pkg)) return null
        val label = appLabel(packageName) ?: return null
        val elements = ScreenReader.read(listOf(w), screenWidth, screenHeight).entries.map { it.element }
        val options = LaunchChooser.options(label, elements, profiles?.get(packageName).orEmpty()) ?: return null
        return LaunchChoice(pkg, options)
    }

    /** 最上面一个读得到的窗口换成了系统包的(不是 [packageName]、也不是启动前的 [before]):那个包;不是为 null。 */
    internal fun systemPickerOf(packageName: String, before: String?): String? {
        val pkg = topWindowPackage() ?: return null
        return pkg.takeIf { it != packageName && it != before && isSystemPackage(it) }
    }

    internal val systemPackages = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /** 系统自带的包;Mika 自己看不到的包(安卓 11 起的包可见性)问内置助手。 */
    internal fun isSystemPackage(pkg: String): Boolean = pkg in systemPickers || systemPackages.getOrPut(pkg) {
        val flags = runCatching { a11y.packageManager.getApplicationInfo(pkg, 0).flags }.getOrNull()
        if (flags != null) flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        else runCatching { shell.isSystemPackage(pkg) }.getOrDefault(false)
    }

    internal fun appLabel(pkg: String): String? = runCatching {
        val pm = a11y.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrNull()?.takeIf { it.isNotBlank() }

    /** 也装在别的用户里的 App(包名 → 那几份用户的名字);第一次问内置助手,之后用这份。问不到时不记,下次再问。 */
    @Volatile internal var profiles: Map<String, List<String>>? = null

    override suspend fun otherProfiles(): Map<String, List<String>> = withContext(Dispatchers.IO) {
        profiles ?: readProfiles()?.also { profiles = it }.orEmpty()
    }

    internal fun readProfiles(): Map<String, List<String>>? {
        val me = myUser
        val users = AppProfiles.parseUsers(runCatching { shell.listUsers() }.getOrNull() ?: return null).filter { it.id != me && it.running }
        return AppProfiles.alsoIn(users.associateWith { u ->
            AppProfiles.parsePackages(runCatching { shell.listPackages(u.id) }.getOrNull() ?: return null)
        })
    }

    /** 能打开的另一份 App(规则见 [AppCopies],内置助手判哪几份用户能用);每次现问,问不到为空。 */
    override suspend fun appCopies(): List<AppCopy> = withContext(Dispatchers.IO) {
        runCatching { AppCopyReader.read(shell, listApps()) }.getOrNull().orEmpty()
            .also { copies -> copiedPackages = copiedPackages + copies.map { it.packageName } }
    }

    /** 列出过另一份的包:换没换成另一份([switchedTo])只对它们问。 */
    @Volatile internal var copiedPackages: Set<String> = emptySet()

    /** 任务所属的用户;任务不存在或问不到为 -1。 */
    internal fun userOf(task: Int): Int = if (task < 0) -1 else runCatching { shell.userOfTask(task) }.getOrDefault(-1)

    // ---------- 核实 ----------

    /**
     * 执行动作,等界面安静后比对前后指纹;再看前台有没有被切走。动作前后盯着主屏:动作让 App 开到了用户主屏上就挪回来,
     * 结果里报 opened(见 [takeSpill])。上一个动作过了一会儿才开到主屏上的,这一个动作不做,先说屏幕变了。
     */
    /** 切屏/焦点丢失与连续两帧冻结自愈守卫。 */
    internal val focusGuard = ScreenFocusGuard(
        displayAlive = { id -> id >= 0 && display.current?.displayId == id && runCatching { shell.identity(); true }.getOrDefault(false) },
        topPackageOnDisplay = { id ->
            val t = runCatching { shell.topTaskId(id) }.getOrDefault(-1)
            if (t >= 0) runCatching { shell.packageOfTask(t) }.getOrNull() else null
        },
        relaunchTarget = { id, pkg ->
            val code = runCatching { shell.startApp(id, pkg) }.getOrDefault(-1)
            val ok = code == com.wangzan101.mika.cap.phone.shell.ShellService.START_OK ||
                code == com.wangzan101.mika.cap.phone.shell.ShellService.START_OK_COLD_IGNORED
            if (ok) awaitContent()
            ok
        },
    )

    internal fun isBlankFrame(): Boolean? = if (mainScreenMode) null else display.current?.isBlankFrame()

    internal fun hasMeaningfulContent(): Boolean = runCatching {
        read().entries.count { it.element.meaningful } >= 2
    }.getOrDefault(false)

    /** A cached ref, a guessed coordinate or a fallback may never override a
     * newly protected page. Fail closed if there isn't one readable owner. */
    internal fun taskSurfaceAllowed(): Boolean {
        if (!DevPrivacyFence.enabled) return true
        if (!hasDisplay) return false
        val generation = ScreenAccessibility.windowGeneration()
        val live = read()
        val pkg = live.topPackage ?: return false
        val access = appAccess.current()
        return !live.passwordField && live.entries.isNotEmpty() && !DevPrivacyFence.privateApp(pkg) &&
            live.windows.singleOrNull { it.type == "application" }?.packageName == pkg &&
            access.denial(pkg) == null && access.classifications[pkg]?.category != AppCategory.Finance &&
            generation == ScreenAccessibility.windowGeneration()
    }

    internal suspend fun verified(
        relocatedTo: String? = null,
        fallback: (suspend (EventClock) -> Boolean)? = null,
        secondaryRetry: (suspend (EventClock) -> Boolean)? = null,
        retryWhenUnchanged: Boolean = true,
        action: suspend () -> Boolean,
    ): ActionResult {
        if (!mainScreenMode) {
            spill.lateSpill()?.let { return ActionResult.Failed("opened_elsewhere", spill.hintLateSpill(it.opened)) }
            // 动作前校验虚拟屏存活且目标 App 在栈顶；焦点丢失时自动拉起目标 Activity 自愈
            val preCheck = focusGuard.ensureReadyBeforeAction(displayId, targetPackage, handedOver())
            if (preCheck == ScreenFocusGuard.CheckOutcome.DISPLAY_DEAD) {
                display.invalidate()
                return ActionResult.Failed("display_dead")
            }
        }
        if (!taskSurfaceAllowed()) return ActionResult.Failed("app_access_protected")
        val beforeTree = treeHash()
        val beforeFrame = frameSignature()
        val beforeInitialPkg = foregroundTaskPackage() ?: ScreenReader.topPackage(windows())
        val mainSurfaceWithoutFrame = mainScreenMode && beforeFrame == null && !hasMeaningfulContent()
        // 只有可能补点的动作才需要在动作前记住前台包名和输入法边界,其余动作不白读两次窗口
        val backup = fallback?.takeIf { retryWhenUnchanged && !mainSurfaceWithoutFrame }
        val beforePkg = backup?.let { ScreenReader.topPackage(windows()) }
        val beforeIme = if (backup != null) textInput.imeBounds() else null
        val w = if (mainScreenMode) null else spill.armSpillWatch()
        var changed = withEventClock { clock ->
            clock.mark()
            if (StepTimer.measure(StepTimer.Part.Gesture) { taskSurfaceAllowed() && action() }) {
                capture.invalidateMainFrameCache()
                if (mainSurfaceWithoutFrame) {
                    awaitChange(clock, beforeTree, null, fallback = null, capMs = MAIN_SURFACE_SETTLE_MS, pollMs = 40L)
                    true
                } else {
                    val retry: (suspend () -> Boolean)? = if (backup != null) {
                        {
                            if (!handedOver() && ScreenReader.topPackage(windows()) == beforePkg && textInput.imeBounds() == beforeIme) {
                                taskSurfaceAllowed() && backup(clock)
                            } else false
                        }
                    } else null
                    awaitChange(clock, beforeTree, beforeFrame, retry)
                }
            } else if (fallback != null && !mainSurfaceWithoutFrame) {
                if (taskSurfaceAllowed() && fallback(clock)) {
                    capture.invalidateMainFrameCache()
                    awaitChange(clock, beforeTree, beforeFrame)
                } else null
            } else {
                null
            }
        } ?: return ActionResult.Failed("action_failed")
        // Layer-3 点击后验防落空: 界面无变化时使用事件驱动自适应等待（安静 120ms 即提前返回，上限 350ms）
        if (!changed && !mainSurfaceWithoutFrame && retryWhenUnchanged && secondaryRetry != null) {
            withEventClock { it.awaitQuiet(ADAPTIVE_POST_TAP_QUIET_MS, POST_TAP_SETTLE_MS) }
            val lateChanged = treeHash() != beforeTree || FrameMath.differs(beforeFrame, frameSignature())
            if (lateChanged) {
                changed = true
            } else {
                val nudged = withEventClock { clock ->
                    clock.mark()
                    if (taskSurfaceAllowed() && secondaryRetry(clock)) awaitChange(clock, beforeTree, beforeFrame) else false
                }
                if (nudged) changed = true
            }
        }
        // 连续 2 帧图像哈希完全一致且无变化时自动重新拉起目标 Activity 并重试一次动作
        if (!mainScreenMode) {
            val afterFrameHash = ScreenFocusGuard.hashLumaGrid(frameSignature())
            if (!changed && retryWhenUnchanged && focusGuard.onPostActionFrame(displayId, targetPackage, afterFrameHash, changed = false, handedOver = handedOver())) {
                val retried = withEventClock { clock ->
                    clock.mark()
                    if (StepTimer.measure(StepTimer.Part.Gesture) { taskSurfaceAllowed() && action() }) {
                        awaitChange(clock, beforeTree, frameSignature(), null)
                    } else false
                }
                if (retried) changed = true
            } else if (changed) {
                focusGuard.onPostActionFrame(displayId, targetPackage, afterFrameHash, changed = true, handedOver = handedOver())
            }
        }
        if (!changed && !mainSurfaceWithoutFrame && retryWhenUnchanged && secondaryRetry == null) {
            withEventClock { it.awaitQuiet(ADAPTIVE_POST_TAP_QUIET_MS, POST_TAP_SETTLE_MS) }
            val latePkg = foregroundTaskPackage() ?: ScreenReader.topPackage(windows())
            if (treeHash() != beforeTree || FrameMath.differs(beforeFrame, frameSignature()) ||
                (beforeInitialPkg != null && latePkg != null && latePkg != beforeInitialPkg)
            ) {
                changed = true
            }
        }
        val afterPkg = foregroundTaskPackage() ?: ScreenReader.topPackage(windows())
        if (beforeInitialPkg != null && afterPkg != null && afterPkg != beforeInitialPkg) {
            changed = true
        }
        // 从挪回来的任务里又打开了一个的,一并算进来
        val profile = if (w != null) spill.adoptFromAdopted(w) else null
        val spilled = if (w != null) spill.takeSpill(w) else null
        return ok(
            changed = changed || spilled?.opened?.pulledBack == true,
            relocatedTo = relocatedTo,
            spill = spilled,
            inProfile = profile,
            beforePackage = beforeInitialPkg,
        )
    }

    // ---------- 开到用户主屏上的 ----------

    /**
     * 系统在用户主屏上问打开哪一个、等用户选的那一次:[taskId] 问的那个窗口的任务,[packageName] 它的包,[app] 问的是哪个 App,
     * [topBefore] 它出来前主屏最上面的任务,[agentTop] 那时 Mika 屏上最上面的任务,[since] 它出来的时刻。
     * 选择框从不挪:挪了屏它要按新屏重建,有的重建时自己关掉;Mika 也不替别的 App 重新打开它(打开的一方得是原来那个 App)。
     */
    class UserPick(val taskId: Int, val packageName: String, val app: String?, val topBefore: Int, val agentTop: Int, val since: Long)

    /** 用户选完之后:选出来的 App 要用户亲手处理([NeedsUser],留在主屏),其余的已经办好(结果在下一次读屏或动作里报)。 */
    sealed interface PickResult {
        data object Settled : PickResult
        class NeedsUser(val taskId: Int, val packageName: String, val app: String?, val userId: Int) : PickResult
    }

    /** 「App 被开到用户主屏上」的子对象:挪回 / 等用户选,见 [ScreenSpill]。 */
    internal val spill = ScreenSpill(this)

    /** 正等着用户在主屏上选;任务据此停住,胶囊上请用户选一下。 */
    val userPick: StateFlow<UserPick?> get() = spill.userPick

    /**
     * 任务在下一个改动屏幕的动作前调:等用户在主屏上选完(选之前一直盯着主屏)。选完后,开到主屏上的普通页面挪回 Mika 的屏
     * (只挪,打开它的仍是原来那个 App);要用户亲手处理的(要输密码、窗口读不到,像付款、指纹)留在主屏,返回 [PickResult.NeedsUser];
     * 开在了 Mika 屏上的一并算进来;用户把问题关了就照实说。没在等时为 null。
     */
    suspend fun awaitUserPick(): PickResult? = spill.awaitUserPick()

    /** 用户处理完([PickResult.NeedsUser])点了继续:它还在主屏上就挪回 Mika 的屏接着做,已经关了就照实说。 */
    suspend fun afterUserStep(r: PickResult.NeedsUser) = spill.afterUserStep(r)

    /** 等界面稳定后比对指纹(规则见 [ChangeWait]);确认变了立即返回 true。 */
    internal suspend fun awaitChange(
        clock: EventClock,
        beforeTree: Long,
        beforeFrame: IntArray?,
        fallback: (suspend () -> Boolean)? = null,
        pollMs: Long = ChangeWait.FAST_POLL_MS,
        capMs: Long = ChangeWait.FAST_CAP_MS,
    ): Boolean = StepTimer.settle {
        ChangeWait.awaitStableChange(
            now = SystemClock::uptimeMillis,
            sleep = { delay(it) },
            frame = ::frameSignature,
            quietForMs = clock::quietForMs,
            treeChanged = { treeHash() != beforeTree },
            beforeFrame = beforeFrame,
            fallback = fallback,
            pollMs = pollMs,
            capMs = capMs,
        )
    }

    /** 前台不是目标 App、也不是它调起的系统页面或系统选择器时,返回当前前台包名及是否由目标 App 打开。 */
    internal fun switchedTo(): AppSwitch.Switch? {
        val target = _target.value
        return AppSwitch.switchedTo(
            targetPackage,
            ScreenReader.topPackage(windows()),
            // 从用户主屏挪回来的(及从它们里面打开的)也是目标 App 这一路打开的
            sameTask = {
                val top = runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)
                top >= 0 && (target != null && target.taskId == top || top in spill.adopted)
            },
            partOfTask = chooserPackage?.let { systemPickers + it } ?: systemPickers,
            settingsPage = { it == settingsPackage },
            // 同一个 App 装了两份:最上面换成了另一份用户里的那份(不是目标任务、也不是挪回来的)也算被切走
            // 只在目标是另一份、或这个 App 列出过另一份时才问任务(只装一份的 App 每个动作不多问两次)
            otherCopy = {
                target != null && target.userId >= 0 && (target.userId != myUser || target.packageName in copiedPackages) && run {
                    val top = runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)
                    top >= 0 && top != target.taskId && top !in spill.adopted && userOf(top).let { it >= 0 && it != target.userId }
                }
            },
        )
    }

    /**
     * 打开时目标 App 还没到前台(系统先问打开哪一个、启动慢),之后它到了最上面:记下它的任务编号,
     * 任务服务才能据此静音、盯着它有没有被挪走。
     */
    internal suspend fun adoptTargetTask(): String? {
        val t = _target.value ?: return null
        if (t.taskId >= 0 || foregroundTaskPackage() != t.packageName) return null
        val task = runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)
        if (task < 0) return null
        val user = userOf(task)
        _target.value = TargetApp(t.packageName, task, user)
        // 系统问过打开哪一个(装了两份):报开的是哪一份
        return spill.inProfileOf(t.packageName, user)
    }

    /** 带上「是否被切走」的动作结果;[spill] 是这个动作开到用户主屏上的 App,[inProfile] 见 [ActionResult.Ok.inProfile]。 */
    internal suspend fun ok(
        changed: Boolean? = null, relocatedTo: String? = null, verification: Verification? = null,
        hint: String? = null, secret: Boolean = false, spill: ScreenSpill.Spill? = null, inProfile: String? = null,
        beforePackage: String? = null,
    ): ActionResult.Ok {
        val adopted = adoptTargetTask()
        val shown = shownCopy()
        val profile = adopted ?: inProfile ?: shown?.first
        val sw = switchedTo()
        val unexpectedPkg = if (sw == null && targetPackage == null && beforePackage != null) {
            val nowPkg = foregroundTaskPackage() ?: ScreenReader.topPackage(windows())
            val expectedParts = chooserPackage?.let { systemPickers + it } ?: systemPickers
            nowPkg?.takeIf {
                it != beforePackage &&
                    !LaunchVerification.isLauncherOrSelf(beforePackage, a11y.packageName, LaunchVerification.homePackages(a11y.packageManager)) &&
                    it != a11y.packageName &&
                    it != settingsPackage &&
                    it !in expectedParts
            }
        } else null
        return ActionResult.Ok(
            changed = changed, appSwitched = sw?.packageName ?: unexpectedPkg, switchedByTarget = sw?.byTarget == true,
            relocated = relocatedTo != null, relocatedTo = relocatedTo, verification = verification, hint = hint, secret = secret,
            chooser = spill?.chooser, opened = spill?.opened, inProfile = profile,
            profileUser = shown?.second, requestedUser = requestedUser.takeIf { shown != null },
        )
    }

    /** 打开 App 时要的那份用户(另一份);要的是本来那份、或这次不是打开 App 为 null。 */
    @Volatile internal var requestedUser: Int? = null

    /**
     * 目标 App 装了两份(列出过另一份、要的就是另一份,或打开的就是另一份)时,此刻 Mika 屏上是哪一份:(inProfile, 所属用户)。
     * 只装一份、最上面不是它或读不到为 null;只装一份的 App 不多问。
     */
    internal fun shownCopy(): Pair<String, Int>? {
        val t = _target.value ?: return null
        if (requestedUser == null && t.packageName !in copiedPackages && (t.userId < 0 || t.userId == myUser)) return null
        if (foregroundTaskPackage() != t.packageName) return null
        val user = userOf(runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)).takeIf { it >= 0 } ?: return null
        return (if (user == myUser) OpenedElsewhere.MAIN_PROFILE else OpenedElsewhere.OTHER_PROFILE) to user
    }

    // ---------- 输入框 ----------
    // 编号解析、找输入框见 FieldResolver.kt;写字进框见 ClipboardInput.kt;点击、手势、注入触摸见 TouchInjector.kt

    internal sealed interface Field {
        /** [tapped]:给的元素本身不是输入框,点了它之后才出现(或聚焦了)真正的输入框。 */
        class Found(val node: AccessibilityNodeInfo, val tapped: Boolean = false, val relocatedTo: String? = null) : Field
        class Missing(val reason: String) : Field
    }

    /** 认「同一个输入框」用的特征:类型、资源 ID、位置大小。 */
    internal data class FieldShape(
        val pkg: String?, val windowId: Int, val cls: String?, val rid: String?, val rect: Rect,
    ) {
        companion object {
            fun of(n: AccessibilityNodeInfo) =
                FieldShape(n.packageName?.toString(), n.windowId, n.className?.toString(), n.viewIdResourceName,
                    Rect().also(n::getBoundsInScreen))
        }
    }

    /** [node] 自己或往上 [MAX_ANCESTORS] 层里第一个满足 [test] 的。 */
    internal fun ancestorOrSelf(node: AccessibilityNodeInfo, test: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? =
        node.selfAndAncestors(MAX_ANCESTORS).firstOrNull(test)

    /** [node] 自己或下面(广度优先,最多 [MAX_DESCENDANTS] 个)第一个满足 [test] 的。 */
    internal fun descendant(node: AccessibilityNodeInfo, test: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? =
        node.breadthFirst(MAX_DESCENDANTS).firstOrNull(test)

    // ---------- 画面 ----------

    /** 预览帧的粗粒度亮度格子;没有画面时为 null。 */
    internal fun frameSignature(): IntArray? {
        val bmp = display.current?.frames?.value ?: return null
        return runCatching { FrameMath.lumaGrid(bmp.width, bmp.height, bmp::getPixel) }.getOrNull()
    }

    /** 画面是否全黑;安全窗口和虚拟屏合成失败都可能产生这种帧,不能单靠它判原因。 */
    internal fun frameBlack(): Boolean? {
        val bmp = display.current?.frames?.value ?: return null
        return runCatching { FrameMath.isBlack(bmp.width, bmp.height, bmp::getPixel) }.getOrNull()
    }

    /** 基于无障碍事件流判断当前屏幕是否已安静至少 [quietMs] 毫秒（供 UiSettledWaiter 动态等待使用）。 */
    fun isUiSettled(quietMs: Long = 150L): Boolean {
        val last = ScreenAccessibility.lastEventUptimeMs(displayId)
        if (last <= 0L) return true
        return (SystemClock.uptimeMillis() - last) >= quietMs
    }

    // ---------- 事件时钟 ----------

    /** 记录这块屏上最近一次界面事件的时间。 */
    internal class EventClock {
        internal val last = AtomicLong(SystemClock.uptimeMillis())
        fun mark() = last.set(SystemClock.uptimeMillis())
        fun quietForMs() = SystemClock.uptimeMillis() - last.get()

        /** 等到连续 [quietMs] 没有界面事件;[capMs] 内等到返回 true。 */
        suspend fun awaitQuiet(quietMs: Long, capMs: Long): Boolean = StepTimer.settle { quiet(quietMs, capMs) }

        private suspend fun quiet(quietMs: Long, capMs: Long): Boolean {
            val deadline = SystemClock.uptimeMillis() + capMs.coerceAtLeast(0)
            while (true) {
                val now = SystemClock.uptimeMillis()
                val quietFor = now - last.get()
                if (quietFor >= quietMs) return true
                if (now >= deadline) return false
                delay(min(quietMs - quietFor, deadline - now).coerceIn(10, 100))
            }
        }
    }

    /** 在订阅该屏无障碍事件期间执行 [block];订阅先于 block 建立,不会漏掉动作引起的第一批事件。 */
    internal suspend fun <T> withEventClock(block: suspend (EventClock) -> T): T = coroutineScope {
        val clock = EventClock()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            a11y.eventsFor(displayId).collect { if (it.eventType and IGNORED_EVENTS == 0) clock.mark() }
        }
        try {
            block(clock)
        } finally {
            job.cancel()
        }
    }

    internal companion object {
        const val TAG = "MikaScreen"
        /** 动作开始后多久之内主屏冒出来的任务算这个动作开出来的。 */
        const val SPILL_WINDOW_MS = 6_000L
        /** 用户在主屏上点了之后多久内 Mika 屏上冒出来的 App 算用户点开的。 */
        const val USER_OPEN_WINDOW_MS = 3_000L
        /**
         * 窗口的宽、高都至少有主屏的这么多才算整屏的页面;比这小的是对话框、底部弹层一类。
         * 留得宽一些:状态栏、导航栏、挖孔会让整屏 App 的窗口也比屏小一截,横屏时导航栏还在侧边。
         */
        const val FULL_SCREEN_SHARE = 0.8f
        /** 刚冒出来的窗口可能还在开场动画里:等这么久再看一次,确认它是不是一直不是整屏。 */
        const val POPUP_SETTLE_MS = 300L
        /** 自适应点击后置安静判定时长：无障碍事件安静满该时长即提前返回，免去固定 350ms 盲等。 */
        const val ADAPTIVE_POST_TAP_QUIET_MS = 120L
        const val MAX_USER_TAPS = 32
        /** 用户在主屏的选择框里选了之后,等选中的 App 上来最多多久;等着用户选时多久看一次。 */
        const val PICK_WAIT_MS = 3_000L
        const val PICK_POLL_MS = 300L
        /** 选择框关掉之前多久冒出来的也算选出来的(看选择框关没关是隔一会儿看一次的)。 */
        const val PICK_SLACK_MS = 1_000L
        /** 选出来的 App 上来后,至多等这么久读它的窗口,看要不要用户亲手处理。 */
        const val PICK_READ_MS = 2_000L
        val NO_APP_OPEN = ActionResult.Failed("no_app_open")
        const val NO_FOCUS = "no_focus"
        const val EDITOR_NOT_VISIBLE = "editor_not_visible"
        const val PER_USER_RANGE = 100_000
        /** Mika 所在的用户:本来那份 App 在这里。 */
        val myUser: Int get() = AppCopyReader.myUser
        const val COPY_NOT_FOUND = "copy_not_found"
        const val COPY_NOT_OPENED = "copy_not_opened"
        const val PASTE_UNAVAILABLE = "paste_unavailable"
        const val INPUT_NOT_SENT = "input_not_sent"
        const val HINT_PASTE_BLOCKED = "The clipboard could not be used safely right now. " +
            "Call hand_to_user so the user can type in this field."
        val IN_USE_BY_OTHER = ActionResult.Failed(APP_IN_USE_BY_OTHER_TASK)

        const val QUIET_MS = 260L

        /** 停留里轻轻滚的那块可滚动内容至少占屏幕这么大。 */
        const val IDLE_MIN_AREA = 0.5

        /** 停留里轻轻滚一下至少这么多像素(再少看不出)。 */
        const val IDLE_MIN_PX = 8

        /** 停留里轻轻滚一下的时长:够慢,当慢拖,停稳再抬手。 */
        const val IDLE_SCROLL_MS = 650L
        const val CHECK_CAP_MS = 1_100L
        const val SECOND_LOOK_QUIET_MS = 180L
        const val SECOND_LOOK_CAP_MS = 550L
        const val SETTLE_CAP_MS = 1_400L
        const val POST_TAP_SETTLE_MS = 350L
        const val MAIN_SURFACE_SETTLE_MS = 220L
        const val READBACK_QUIET_MS = 120L
        const val READBACK_CAP_MS = 550L
        const val LAUNCH_WAIT_MS = 5_000L
        const val IN_USE_RETRY_MS = 3_000L
        const val IN_USE_POLL_MS = 500L
        const val POLL_MS = 50L
        /** 设闹钟后等系统的下一个闹钟变,最多这么久、这么久看一次。 */
        const val ALARM_WAIT_MS = 3_000L
        const val ALARM_POLL_MS = 150L
        const val SYSTEM_ACTION_REQUEST = 0x5A
        /** 拖滚轮的时长:不短于节奏里的慢拖时长,松手时已经停住。 */
        const val WHEEL_DRAG_MS = 1_000L
        /** 慢拖拖不动时快划一下的时长(像人手划滚轮)。 */
        const val WHEEL_SWIPE_MS = 400L
        const val TYPE_ATTEMPTS = 2
        const val WEB_VIEW = "android.webkit.WebView"
        const val PASTE_WAIT_MS = 1_500L
        const val PASTE_MENU_MIN_HOLD_MS = 800L
        const val PASTE_MENU_WAIT_MS = 3_000L
        const val HINT_PASTE_UNAVAILABLE = "This field only receives real input (it needs a paste), but the clipboard could not be used safely, " +
            "so the text may only be displayed and the app may not have received it. Check that the app reacted (e.g. its save button became enabled) " +
            "before relying on it; if it did not, call hand_to_user so the user can type it."
        const val HINT_TAPPED_TO_FOCUS = "The element you gave is not a text field itself, so it was tapped first and the text went into the field that got focus after the tap (often a separate search page). Check which field holds your text before submitting."
        const val HINT_FIELD_REPLACED = "Tapping the field opened a new input in its place (often a separate search page), so the text went into the field that holds focus now. Check which field holds your text before submitting."
        const val HINT_FOCUS_UNCONFIRMED = "The field did not confirm input focus after both focus and tap, so the text was written directly. Trust the readback verification, not the focus state."
        const val FOCUS_WAIT_MS = 2_000L
        const val SAME_FIELD_SIZE = 0.03
        val SEARCH_WORDS = listOf("搜索", "搜一搜", "查找", "search")
        const val HINT_READBACK_FROZEN = "The field keeps reporting the same text, so what was typed could not be read back; " +
            "but new text containing it appeared on the screen after typing (e.g. suggestions), so the app seems to have received it. Observe to check before submitting."
        const val HINT_SHARE_PICKER = "The system is asking which of the app's share screens to use (the screen lists them). " +
            "Tap the one the task needs (for a message, the one that sends to a contact or chat); do not share again."
        const val HINT_COLD_IGNORED = "coldIgnored: app has a task outside Mika's screen, so it was not restarted (that would wipe the user's state there). It was opened as-is; navigate back to its start screen yourself if needed."
        const val MAX_ANCESTORS = 8
        const val MAX_DESCENDANTS = 500

        // 悬停、触摸探索、手势识别、无障碍焦点这些不是界面内容的变化
        const val IGNORED_EVENTS = AccessibilityEvent.TYPE_VIEW_HOVER_ENTER or AccessibilityEvent.TYPE_VIEW_HOVER_EXIT or
            AccessibilityEvent.TYPE_TOUCH_EXPLORATION_GESTURE_START or AccessibilityEvent.TYPE_TOUCH_EXPLORATION_GESTURE_END or
            AccessibilityEvent.TYPE_GESTURE_DETECTION_START or AccessibilityEvent.TYPE_GESTURE_DETECTION_END or
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_START or AccessibilityEvent.TYPE_TOUCH_INTERACTION_END or
            AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED or AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED
    }
}

/** 桌面上能打开的 App(包名, 显示名),不含 Mika 自己;只用包管理器,不要内置助手和无障碍。 */
fun launchableApps(pm: android.content.pm.PackageManager, ownPackage: String): List<Pair<String, String>> {
    val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return pm.queryIntentActivities(launcher, 0)
        .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
        .filter { it.first != ownPackage }
        .distinctBy { it.first }
        .sortedBy { it.second }
}
