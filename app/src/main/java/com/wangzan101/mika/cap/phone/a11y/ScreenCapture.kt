package com.wangzan101.mika.cap.phone.a11y

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.DevPrivacyFence
import com.wangzan101.mika.core.screen.uistate.OpenedElsewhere
import com.wangzan101.mika.core.screen.uistate.ScreenCheck
import com.wangzan101.mika.core.screen.uistate.ScreenDiagnosis
import com.wangzan101.mika.core.screen.uistate.ScreenEvent
import com.wangzan101.mika.core.screen.uistate.ScreenFacts
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.VisibleTextLine
import com.wangzan101.mika.core.screen.visual.FrameGrid
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 读屏 / 截图 / 界面事件:把 Agent 虚拟屏读成快照与文字,截帧,监视界面事件。
 * 共享 [AndroidScreen] 的字段与方法经 [screen] 后向引用访问。
 */
internal class ScreenCapture(private val screen: AndroidScreen) {
    @Volatile private var lastSelfHealAtMs = 0L
    private val mainFrameLock = Any()
    private var cachedMainBitmap: android.graphics.Bitmap? = null
    private var cachedMainEpoch: Long? = null
    private var cachedMainCapturedAtMs = 0L
    private var mainFrameGeneration = 0L
    private val mainCacheHandler = Handler(Looper.getMainLooper())
    private val expireMainFrame = Runnable {
        synchronized(mainFrameLock) {
            if (SystemClock.uptimeMillis() - cachedMainCapturedAtMs >= MAIN_FRAME_CACHE_MS) clearMainFrame()
        }
    }

    internal fun invalidateMainFrameCache() {
        synchronized(mainFrameLock) {
            mainFrameGeneration++
            clearMainFrame()
        }
    }

    private fun clearMainFrame() {
        mainCacheHandler.removeCallbacks(expireMainFrame)
        cachedMainBitmap?.recycle()
        cachedMainBitmap = null
        cachedMainEpoch = null
        cachedMainCapturedAtMs = 0L
    }

    private fun standAlone(): Long? {
        val app = screen.a11y.application as? com.wangzan101.mika.MikaApp ?: return null
        if (app.appAccess.sensitiveUi || app.phone.smsLogin.privateLoginActive) return null
        return GuardedMainDisplay.standaloneEpoch()
    }

    internal fun windows() = if (standAlone() == null) emptyList() else screen.a11y.windowsOn(screen.displayId)
    /**
     * 应用访问的窗口探针:屏上各 App 窗口的归属,只读根节点的包名、不读内容。读不到根节点的那一项为 null(归属未知);
     * 没有 App 窗口时是最上面任务的 App,也没有就是空屏(空列表)。规则和读屏结果里的窗口归属一致。
     */
    suspend fun accessPackages(): List<String?> = withContext(Dispatchers.IO) {
        if (!screen.hasDisplay) return@withContext emptyList()
        val packages = windows().filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .map { it.root?.packageName?.toString() }
        packages.ifEmpty { listOfNotNull(foregroundTaskPackage()) }
    }

    internal fun read(): ScreenRead {
        val active = windows()
        if (DevPrivacyFence.enabled) {
            val policy = screen.appAccess.current()
            // Do not traverse a protected app merely to decide whether a later
            // action is permitted. Deny the whole surface on mixed owners.
            val owners = active.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .map { it.root?.packageName?.toString() }.distinct()
            if (owners.size > 1 || owners.any { pkg ->
                    pkg == null || DevPrivacyFence.privateApp(pkg) || policy.denial(pkg) != null ||
                        policy.classifications[pkg]?.category == com.wangzan101.mika.core.device.access.AppCategory.Finance
                }) {
                return ScreenRead(emptyList(), 0L, emptyList(), passwordField = true, hasAppWindow = false, topPackage = null)
            }
        }
        return ScreenReader.read(
            active,
            screen.screenWidth,
            screen.screenHeight,
            excludeRect = if (screen.mainScreenMode) OverlayExclusion.currentRect() else null,
        )
    }
    internal fun treeHash() = ScreenReader.hash(windows())

    /** 显式使用系统命令或事件工具时按需建屏;普通任务等到第一次打开 App 才建。 */
    suspend fun ensureDisplay() { screen.display.get() }

    // ---------- 读屏 ----------

    suspend fun snapshot(): ScreenSnapshot = capture(register = true)

    // 不进编号登记表:模型手里最新的 ref 仍然有效
    suspend fun peek(): ScreenSnapshot = capture(register = false)

    /** Device-local SMS verification needs the exact IDs, including IDs on labelled buttons. */
    internal suspend fun smsSnapshot(register: Boolean): ScreenSnapshot =
        capture(register, fullResourceIds = true)

    internal suspend fun capture(register: Boolean, fullResourceIds: Boolean = false): ScreenSnapshot = withContext(Dispatchers.IO) {
        if (standAlone() == null) {
            invalidateMainFrameCache()
            return@withContext ScreenSnapshot(snapshotId(), null, emptyList(), screen.screenWidth, screen.screenHeight,
                hasWindow = false, protected = true, captureError = "CAPTURE_PROTECTED")
        }
        if (!screen.hasDisplay) return@withContext ScreenSnapshot(snapshotId(), null, emptyList(), screen.screenWidth, screen.screenHeight, hasWindow = false)
        // 上一个动作过了一会儿才开到用户主屏上的:先挪回来再读(只在模型要读的这一屏上做,不在判效果的那一眼里做)
        val late = if (register) screen.spill.lateSpill() else null
        var r = read()
        fun suppressed(): ScreenSnapshot {
            invalidateMainFrameCache()
            return ScreenSnapshot(snapshotId(), null, emptyList(), screen.screenWidth, screen.screenHeight,
                hasWindow = false, protected = true, captureError = "CAPTURE_PROTECTED")
        }
        if (DevPrivacyFence.enabled && r.passwordField) return@withContext suppressed()
        var after = treeHash()
        var foreground = if (r.topPackage == null) foregroundTaskPackage() else null
        // 多会话虚拟屏释放或系统回收焦点后可能瞬间空屏:若目标 App 不在用户主屏，自动拉回本虚拟屏自愈，防止会话 1 死档。
        if (register && r.topPackage == null && !r.anyAppWindow && foreground == null && recoverLostTargetApp()) {
            r = read()
            if (DevPrivacyFence.enabled && r.passwordField) return@withContext suppressed()
            after = treeHash()
            foreground = if (r.topPackage == null) foregroundTaskPackage() else null
        }
        val snap = NodeSnapshot(snapshotId(), r.entries)
        if (register) screen.ids.put(snap)
        ScreenSnapshot(
            snapshotId = snap.id,
            packageName = r.topPackage,
            elements = r.entries.map { entry ->
                if (fullResourceIds) entry.element.copy(resourceId = entry.locator.resourceId) else entry.element
            },
            width = screen.screenWidth,
            height = screen.screenHeight,
            changedDuringRead = after != r.hash,
            hasWindow = r.anyAppWindow,
            unreadableApp = foreground,
            windows = r.windows,
            // 还在等用户在主屏上选:照样说一声
            opened = late?.opened ?: screen.spill._userPick.value?.let { OpenedElsewhere(it.packageName, it.app, pulledBack = false, picker = true) },
            // 黑帧只说明画面不可用,不能据此声称窗口防截屏;读屏元素仍可作为降级路径。
            captureError = if ((r.anyAppWindow || foreground != null) && frameServable() && screen.frameBlack() == true)
                ScreenDiagnosis.DISPLAY_CAPTURE_UNAVAILABLE else null,
        )
    }

    /**
     * 当本会话已有目标 App 且未交由用户接管，但虚拟屏突然读不到任何窗口与前台任务时（多虚拟屏释放/ROM 焦点扰动），
     * 确认用户未在主屏打开该 App 后，将其自动拉回本虚拟屏并等待窗口重附着。
     */
    private suspend fun recoverLostTargetApp(): Boolean {
        if (!screen.hasDisplay || screen.handedOver()) return false
        val target = screen._target.value ?: return false
        val now = SystemClock.uptimeMillis()
        if (now - lastSelfHealAtMs < SELF_HEAL_COOLDOWN_MS) return false
        lastSelfHealAtMs = now
        val user = if (target.userId >= 0) target.userId else AppCopyReader.myUser
        // 用户正在主屏使用该 App 时绝不抢回
        if (runCatching { screen.shell.visibleOnMainScreen(target.packageName, user) }.getOrDefault(false)) return false
        val displayId = screen.displayId
        if (displayId < 0) return false
        var restored = target.taskId >= 0 && runCatching { screen.shell.moveTask(target.taskId, displayId) }.getOrDefault(false)
        if (!restored) {
            val rc = runCatching {
                if (target.userId >= 0) screen.shell.startAppInUser(displayId, target.packageName, target.userId, false)
                else screen.shell.startApp(displayId, target.packageName)
            }.getOrDefault(-1)
            restored = rc == com.wangzan101.mika.cap.phone.shell.ShellService.START_OK ||
                rc == com.wangzan101.mika.cap.phone.shell.ShellService.START_OK_COLD_IGNORED
        }
        if (restored) delay(SELF_HEAL_SETTLE_MS)
        return restored
    }

    companion object {
        private const val SELF_HEAL_COOLDOWN_MS = 2_000L
        private const val SELF_HEAL_SETTLE_MS = 300L
        private const val MAIN_FRAME_CACHE_MS = 1_200L
        private const val MAIN_BITMAP_MAX_EDGE = 1_280

        internal fun downscaleMainBitmapIfNeeded(
            raw: android.graphics.Bitmap,
            maxEdge: Int = MAIN_BITMAP_MAX_EDGE,
        ): android.graphics.Bitmap {
            val (tw, th) = com.wangzan101.mika.cap.phone.display.FrameMath.computeScaledSize(
                raw.width, raw.height, maxShortEdge = maxEdge, maxLongEdge = maxEdge,
            )
            if (tw >= raw.width && th >= raw.height) return raw
            return runCatching {
                android.graphics.Bitmap.createScaledBitmap(raw, tw, th, true).also { raw.recycle() }
            }.getOrDefault(raw)
        }
    }

    /**
     * 窗口内容读不到时(安全窗口、启动画面、显示在别处),按 Agent 屏上最上面的任务认前台是哪个 App;
     * 屏还没建、没有任务或问不到为 null。
     */
    internal fun foregroundTaskPackage(): String? {
        if (!screen.hasDisplay) return null
        val task = runCatching { screen.shell.topTaskId(screen.displayId) }.getOrDefault(-1)
        if (task < 0) return null
        return runCatching { screen.shell.packageOfTask(task) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    /**
     * Mika 屏上最上面的那个 App(包名、任务、所属用户),每换一个给一次:订阅时先给一次,之后窗口一变(开了新页面、
     * 从别的 App 里点开了另一个 App、另一份顶上来)就重读。屏还没建、没有任务时不给。在调用方的线程上问内置助手。
     */
    fun foregroundApps(): Flow<AndroidScreen.TargetApp> = flow {
        emit(Unit)
        emitAll(screen.a11y.windowChanges())
    }.conflate().mapNotNull {
        if (!screen.hasDisplay) return@mapNotNull null
        val task = runCatching { screen.shell.topTaskId(screen.displayId) }.getOrDefault(-1)
        if (task < 0) return@mapNotNull null
        val pkg = runCatching { screen.shell.packageOfTask(task) }.getOrNull()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        AndroidScreen.TargetApp(pkg, task, screen.userOf(task))
    }.distinctUntilChanged { a, b -> a.packageName == b.packageName && a.userId == b.userId }

    suspend fun screenshotPng(): ByteArray? = withContext(Dispatchers.IO) {
        val epoch = standAlone() ?: return@withContext null
        captureLegacyFrame()?.takeIf { standAlone() == epoch }
    }

    private data class BoundCaptureTarget(val id: Int, val bounds: android.graphics.Rect, val source: GuardedCaptureSource)

    internal suspend fun externalSafeFrame(expected: ScreenSnapshot): ByteArray? = withContext(Dispatchers.IO) {
        if (DevPrivacyFence.enabled) return@withContext null
        val epoch = standAlone() ?: return@withContext null
        val policy = com.wangzan101.mika.core.safety.gate.SensitiveActionRules
        if (!screen.hasDisplay || !policy.cloudCaptureAllowed(expected)) return@withContext null
        val signature = policy.signature(expected) ?: return@withContext null
        val generation = ScreenAccessibility.windowGeneration()
        val displayId = screen.displayId
        val ownedDisplay = screen.display.current
        val sdk = android.os.Build.VERSION.SDK_INT
        val displayBounds = android.graphics.Rect(0, 0, expected.width, expected.height)
        if (displayBounds.isEmpty || expected.width.toLong() * expected.height > 9_000_000L) return@withContext null

        fun target(): BoundCaptureTarget? {
            if (standAlone() != epoch) return null
            if (!screen.hasDisplay || screen.displayId != displayId ||
                screen.screenWidth != expected.width || screen.screenHeight != expected.height) return null
            val visible = screen.a11y.windowsOn(displayId)
            val app = visible.singleOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                ?.takeIf { it.root?.packageName?.toString() == expected.packageName } ?: return null
            val bounds = android.graphics.Rect().also(app::getBoundsInScreen)
            if (bounds.isEmpty || !displayBounds.contains(bounds)) return null
            val isolated = !screen.mainScreenMode && displayId > 0 &&
                ownedDisplay?.displayId == displayId && screen.display.current === ownedDisplay
            val source = GuardedCaptureSource.choose(sdk, isolated, visible.size, bounds == displayBounds)
                ?: return null
            return BoundCaptureTarget(app.id, bounds, source)
        }

        val current = peek()
        if (policy.signature(current) != signature || !policy.cloudCaptureAllowed(current)) return@withContext null
        val bound = target() ?: return@withContext null
        if (generation != ScreenAccessibility.windowGeneration()) return@withContext null
        val shot = when (bound.source) {
            GuardedCaptureSource.WINDOW -> screen.a11y.takeBoundWindowScreenshot(bound.id)
            GuardedCaptureSource.TASK_DISPLAY -> screen.a11y.takeBoundTaskDisplayScreenshot(displayId)
        } as? ScreenAccessibility.MainShot.Ok ?: return@withContext null
        val bitmap = shot.bitmap
        try {
            val after = peek()
            if (target() != bound || generation != ScreenAccessibility.windowGeneration() ||
                policy.signature(after) != signature || !policy.cloudCaptureAllowed(after) ||
                bitmap.width != bound.bounds.width() || bitmap.height != bound.bounds.height() ||
                com.wangzan101.mika.cap.phone.display.FrameMath.isBlankFrame(bitmap.width, bitmap.height, bitmap::getPixel))
                return@withContext null
            // Preserve display coordinates. API 30–33 already require these pixels to fill the task display.
            val frame = android.graphics.Bitmap.createBitmap(expected.width, expected.height, android.graphics.Bitmap.Config.ARGB_8888)
            try {
                frame.eraseColor(android.graphics.Color.BLACK)
                android.graphics.Canvas(frame).drawBitmap(bitmap, bound.bounds.left.toFloat(), bound.bounds.top.toFloat(), null)
                java.io.ByteArrayOutputStream().use { out ->
                    if (frame.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out) &&
                        target() == bound && generation == ScreenAccessibility.windowGeneration()) out.toByteArray() else null
                }
            } finally { frame.recycle() }
        } finally { bitmap.recycle() }
    }

    private suspend fun captureLegacyFrame(): ByteArray? {
        if (DevPrivacyFence.enabled) return null // unbound legacy pixels must not bypass the tree veto
        if (screen.mainScreenMode) {
            return captureMainJpeg()
        }
        // 黑/白单色无效帧不交给模型或 OCR
        if (!frameServable() || screen.frameBlack() == true || screen.isBlankFrame() == true) return null
        return screen.display.current?.latestFrameJpeg()
    }

    private suspend fun captureMainBitmap(): android.graphics.Bitmap? {
        val epoch = standAlone() ?: run { invalidateMainFrameCache(); return null }
        val now = SystemClock.uptimeMillis()
        val generation = synchronized(mainFrameLock) {
            val cached = cachedMainBitmap
            if (cached != null && cachedMainEpoch == epoch && now - cachedMainCapturedAtMs < MAIN_FRAME_CACHE_MS) {
                val cfg = cached.config ?: android.graphics.Bitmap.Config.ARGB_8888
                return cached.copy(cfg, false)
            }
            clearMainFrame()
            mainFrameGeneration
        }
        val a11yBmp = when (val shot = screen.a11y.takeMainScreenshot()) {
            is ScreenAccessibility.MainShot.Ok -> {
                val bmp = shot.bitmap
                if (com.wangzan101.mika.cap.phone.display.FrameMath.isBlankFrame(bmp.width, bmp.height, bmp::getPixel)) {
                    android.util.Log.w(AndroidScreen.TAG, "takeMainScreenshot returned a blank frame")
                    bmp.recycle()
                    null
                } else {
                    android.util.Log.i(AndroidScreen.TAG, "captureMainBitmap via a11y: ${bmp.width}x${bmp.height}")
                    bmp
                }
            }
            ScreenAccessibility.MainShot.Secure -> return null
            is ScreenAccessibility.MainShot.Failed -> {
                android.util.Log.w(AndroidScreen.TAG, "takeMainScreenshot refused or unavailable")
                null
            }
        }
        // Secure, blank, unknown and unsupported are all fail-closed. A shell image is
        // not an equivalent window-bound source and must not be a fallback.
        val rawFresh = a11yBmp ?: return null
        if (standAlone() != epoch) { rawFresh.recycle(); return null }
        val fresh = downscaleMainBitmapIfNeeded(rawFresh)
        synchronized(mainFrameLock) {
            if (mainFrameGeneration == generation) {
                val cfg = fresh.config ?: android.graphics.Bitmap.Config.ARGB_8888
                val cachedCopy = runCatching { fresh.copy(cfg, false) }.getOrNull()
                if (cachedCopy != null) {
                    clearMainFrame()
                    cachedMainBitmap = cachedCopy
                    cachedMainEpoch = epoch
                    cachedMainCapturedAtMs = SystemClock.uptimeMillis()
                    mainCacheHandler.postAtTime(expireMainFrame, cachedMainCapturedAtMs + MAIN_FRAME_CACHE_MS)
                }
            }
        }
        return fresh
    }

    private suspend fun captureMainJpeg(): ByteArray? {
        val bmp = captureMainBitmap() ?: return null
        var scaled: android.graphics.Bitmap? = null
        return try {
            if (com.wangzan101.mika.cap.phone.display.FrameMath.isBlankFrame(bmp.width, bmp.height, bmp::getPixel)) {
                return null
            }
            val (tw, th) = com.wangzan101.mika.cap.phone.display.FrameMath.computeScaledSize(bmp.width, bmp.height, 540, 960)
            val target = if (tw < bmp.width || th < bmp.height) {
                android.graphics.Bitmap.createScaledBitmap(bmp, tw, th, true).also { scaled = it }
            } else bmp
            java.io.ByteArrayOutputStream().use {
                if (!target.compress(android.graphics.Bitmap.CompressFormat.JPEG, 60, it)) return null
                it.toByteArray()
            }
        } finally {
            scaled?.recycle()
            bmp.recycle()
        }
    }
    /** 此刻能不能把 Agent 屏的最新帧交给模型:启动后还没收到新帧时不给,直到新帧到达才解除。 */
    internal fun frameServable(): Boolean = when (FrameFreshness.serve({ screen.display.current?.lastFrameAt() }, screen.frameGuardSince)) {
        FrameFreshness.Serve.Guarded -> false
        FrameFreshness.Serve.Fresh -> {
            screen.frameGuardSince = null
            true
        }
    }

    /** 等这次画面变化之后的首帧;等不到也继续保持保护,不能把旧帧放行。 */
    internal suspend fun awaitFrameAfter(startedAt: Long) {
        screen.frameGuardSince = startedAt
        if (FrameFreshness.awaitNewFrame(
                { SystemClock.uptimeMillis() },
                ::delay,
                { screen.display.current?.lastFrameAt() },
                startedAt,
            )
        ) screen.frameGuardSince = null
    }

    /**
     * 认屏上文字。自绘界面几乎没有无障碍事件,事件安静了画面可能还在过渡:先等画面停稳再认;认的过程中换了整页就按新的一页再认
     * (规则见 [StillFrameRead])。局部在动(动图头像、光标)不影响字的位置,照用,不再整个丢掉。
     */
    suspend fun readVisibleText(): List<VisibleTextLine>? = withContext(Dispatchers.IO) {
        if (DevPrivacyFence.enabled) return@withContext null
        val epoch = standAlone() ?: return@withContext null
        if (!screen.hasDisplay) return@withContext null
        if (screen.mainScreenMode) {
            val bmp = captureMainBitmap() ?: return@withContext null
            var ocrOwnsBitmap = false
            return@withContext try {
                val bmpW = bmp.width
                val bmpH = bmp.height
                if (com.wangzan101.mika.cap.phone.display.FrameMath.isBlankFrame(bmpW, bmpH, bmp::getPixel)) {
                    null
                } else {
                    val (dispW, dispH) = OverlayExclusion.mainDisplaySize(screen.a11y)
                    val rotDeg = DisplayRotationMath.ocrRotationDegrees(
                        bmpW, bmpH, dispW, dispH, OverlayExclusion.mainDisplayRotation(screen.a11y),
                    )
                    if (standAlone() != epoch) return@withContext null
                    ocrOwnsBitmap = true
                    val raw = PhoneOcr.read(bmp, rotDeg)
                    if (standAlone() != epoch) return@withContext null
                    val (logicalW, logicalH) = DisplayRotationMath.logicalSizeForRotation(bmpW, bmpH, rotDeg)
                    val (physW, physH) = if ((dispW > dispH) == (logicalW > logicalH)) dispW to dispH else dispH to dispW
                    val r = OverlayExclusion.currentRect()
                    val excludeBounds = if (r.isEmpty) null else RectBounds(r.left, r.top, r.right, r.bottom)
                    OverlayExclusion.filterOutExcludedOcrLines(raw, physW, physH, excludeBounds)
                }
            } finally {
                if (!ocrOwnsBitmap) bmp.recycle()
            }
        }
        if (!frameServable() || screen.frameBlack() == true || screen.isBlankFrame() == true) return@withContext null
        StillFrameRead.read(SystemClock::uptimeMillis, { delay(it) }, screen::frameSignature) {
            if (standAlone() != epoch) null else screen.display.current?.latestFrameBitmap()?.let { bitmap ->
                if (standAlone() == epoch) PhoneOcr.read(bitmap) else { bitmap.recycle(); null }
            }
        }?.takeIf { standAlone() == epoch }
    }

    suspend fun frameGrid(): FrameGrid? = withContext(Dispatchers.IO) {
        if (DevPrivacyFence.enabled) return@withContext null
        if (standAlone() == null) return@withContext null
        if (!frameServable()) return@withContext null
        val bmp = screen.display.current?.frames?.value ?: return@withContext null
        runCatching { FrameGrid.sample(bmp.width, bmp.height, bmp::getPixel) }.getOrNull()
    }

    suspend fun checkScreen(): ScreenCheck = withContext(Dispatchers.IO) {
        if (!screen.hasDisplay) return@withContext ScreenDiagnosis.classify(
            ScreenFacts(currentApp = null, hasWindow = false, readableElements = 0, changing = false, blackFrames = emptyList(), texts = emptyList(), passwordField = false),
        )
        // 先看界面会不会安静下来:一直有变化就是还在加载
        val quiet = screen.withEventClock { clock -> clock.awaitQuiet(AndroidScreen.QUIET_MS, AndroidScreen.CHECK_CAP_MS) }
        // 安静时看两次;持续全黑只报画面不可用,不把黑像素当成防截屏的证据
        val black = mutableListOf<Boolean>()
        screen.frameBlack()?.let(black::add)
        if (quiet) {
            screen.withEventClock { clock -> clock.awaitQuiet(AndroidScreen.SECOND_LOOK_QUIET_MS, AndroidScreen.SECOND_LOOK_CAP_MS) }
            screen.frameBlack()?.let(black::add)
        }
        val r = read()
        ScreenDiagnosis.classify(
            ScreenFacts(
                currentApp = r.topPackage,
                hasWindow = r.hasAppWindow,
                anyWindow = r.anyAppWindow,
                readableElements = r.entries.count { it.element.meaningful },
                changing = !quiet,
                blackFrames = black,
                texts = r.texts,
                passwordField = r.passwordField,
                foregroundApp = if (r.topPackage == null) foregroundTaskPackage() else null,
            ),
        )
    }

    suspend fun waitStable(timeoutMs: Long): Boolean = withContext(Dispatchers.IO) {
        if (!screen.hasDisplay) return@withContext true
        val eventFlow = screen.a11y.eventsFor(screen.displayId)
            .filter { it.eventType and AndroidScreen.IGNORED_EVENTS == 0 }
            .map { Unit }
        EventDrivenSettler.awaitSettled(
            events = eventFlow,
            now = SystemClock::uptimeMillis,
            sleep = { delay(it) },
            quietMs = EventDrivenSettler.DEFAULT_QUIET_MS,
            minWaitMs = EventDrivenSettler.DEFAULT_MIN_WAIT_MS,
            capMs = timeoutMs.coerceAtLeast(0L),
        ).settled
    }

    /** 这块虚拟屏的下一条界面事件(悬停一类不算);屏还没开时等满时限。 */
    suspend fun awaitChange(timeoutMs: Long): Boolean = withContext(Dispatchers.IO) {
        if (!screen.hasDisplay) { delay(timeoutMs.coerceAtLeast(0)); return@withContext false }
        withTimeoutOrNull(timeoutMs.coerceAtLeast(0)) { screen.a11y.eventsFor(screen.displayId).first { it.eventType and AndroidScreen.IGNORED_EVENTS == 0 } } != null
    }

    suspend fun waitFor(condition: String, value: String?, timeoutMs: Long): Boolean = withContext(Dispatchers.IO) {
        if (!screen.hasDisplay) return@withContext false
        if (condition == "stable") return@withContext waitStable(timeoutMs)
        if (condition !in setOf("appear", "disappear", "activity") || value.isNullOrBlank()) return@withContext false
        coroutineScope {
            val changed = Channel<Boolean>(Channel.CONFLATED)
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                screen.a11y.eventsFor(screen.displayId).collect { event ->
                    if (condition == "activity" && event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                        event.className?.toString()?.contains(value, true) == true) changed.trySend(true)
                    else if (condition != "activity") changed.trySend(false)
                }
            }
            try {
                fun matched(): Boolean = when (condition) {
                    "activity" -> runCatching { screen.shell.topActivity(screen.displayId)?.contains(value, true) == true }.getOrDefault(false)
                    else -> {
                        val r = read()
                        val exists = r.windows.any { w ->
                            w.title?.contains(value, true) == true || w.nodes.any { n -> containsText(n, value) }
                        } || r.texts.any { it.contains(value, true) }
                        exists == (condition == "appear")
                    }
                }
                if (matched()) return@coroutineScope true
                withTimeoutOrNull(timeoutMs.coerceAtLeast(0)) {
                    while (true) {
                        val activityEvent = changed.receive()
                        if (condition == "activity") {
                            if (activityEvent) return@withTimeoutOrNull true
                        } else if (matched()) return@withTimeoutOrNull true
                    }
                    @Suppress("UNREACHABLE_CODE") false
                } ?: false
            } finally { job.cancel(); changed.close() }
        }
    }

    internal fun containsText(node: com.wangzan101.mika.core.screen.uistate.UiTreeNode, text: String): Boolean =
        (!node.secret && (node.text?.contains(text, true) == true || node.description?.contains(text, true) == true)) ||
            node.children.any { containsText(it, text) }

    suspend fun nextEvent(kind: String, packageName: String?, timeoutMs: Long): ScreenEvent? = withContext(Dispatchers.IO) {
        if (kind == "notification") return@withContext withTimeoutOrNull(timeoutMs) {
            screen.a11y.notificationEvents().first { packageName == null || it.packageName == packageName }
        }
        if (!screen.hasDisplay) return@withContext null
        withTimeoutOrNull(timeoutMs) {
            val event = screen.a11y.eventsFor(screen.displayId).first { e ->
                (packageName == null || e.packageName?.toString() == packageName) && when (kind) {
                    "window" -> e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || e.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
                    "content" -> e.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || e.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                    else -> true
                }
            }
            ScreenEvent(AccessibilityEvent.eventTypeToString(event.eventType), event.packageName?.toString(), event.text.joinToString(" ").take(2_000))
        }
    }

    suspend fun watchEvents(kind: String, packageName: String?, durationMs: Long, maxEvents: Int): List<ScreenEvent> = withContext(Dispatchers.IO) {
        if (kind != "notification" && !screen.hasDisplay) return@withContext emptyList()
        val collected = mutableListOf<ScreenEvent>()
        val stream = if (kind == "notification") screen.a11y.notificationEvents().filter { packageName == null || it.packageName == packageName }
        else screen.a11y.eventsFor(screen.displayId)
            .filter { event ->
                (packageName == null || event.packageName?.toString() == packageName) && when (kind) {
                    "window" -> event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
                    "content" -> event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                    else -> true
                }
            }
            .map { event -> ScreenEvent(AccessibilityEvent.eventTypeToString(event.eventType), event.packageName?.toString(),
                event.text.joinToString(" ").ifBlank { event.className?.toString().orEmpty() }.take(2_000)) }
        withTimeoutOrNull(durationMs) { stream.take(maxEvents).collect { collected += it } }
        collected
    }
}
