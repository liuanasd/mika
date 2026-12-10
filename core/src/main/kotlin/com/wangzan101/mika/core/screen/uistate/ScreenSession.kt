package com.wangzan101.mika.core.screen.uistate

import com.wangzan101.mika.core.tool.StepTimer
import com.wangzan101.mika.core.tool.ToolDispatcher
import com.wangzan101.mika.core.screen.visual.FrameDiff
import com.wangzan101.mika.core.screen.visual.FrameGrid
import com.wangzan101.mika.core.screen.visual.Recall
import com.wangzan101.mika.core.screen.visual.Shots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.roundToInt
import com.wangzan101.mika.core.safety.gate.SensitiveActionRules
import com.wangzan101.mika.core.screen.vision.OnDemandVision
import com.wangzan101.mika.core.screen.vision.OnDemandVisionRuntime
import com.wangzan101.mika.core.screen.vision.SomAnnotator
import com.wangzan101.mika.core.screen.vision.VisionStatus
import com.wangzan101.mika.core.screen.vision.visionTrigger
import com.wangzan101.mika.core.screen.vision.LocateRegistry
import com.wangzan101.mika.core.screen.vision.Locator
import com.wangzan101.mika.core.screen.vision.VisionService
import com.wangzan101.mika.core.screen.observation.InputHints
import com.wangzan101.mika.core.screen.observation.Look
import com.wangzan101.mika.core.screen.observation.ObsKind
import com.wangzan101.mika.core.screen.observation.Observation
import com.wangzan101.mika.core.screen.observation.Place
import com.wangzan101.mika.core.screen.observation.Trust
import com.wangzan101.mika.core.prompt.Feedback
import com.wangzan101.mika.core.tool.HINT_PROTECTED
import com.wangzan101.mika.core.tool.HINT_DISPLAY_CAPTURE
import com.wangzan101.mika.core.tool.MAX_READ_CHARS
import com.wangzan101.mika.core.tool.NOTE_CHANGED_DURING_READ
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.okObj
import com.wangzan101.mika.core.net.UrlHost

internal const val MAX_ELEMENTS = 200
/** 手机端元素表上限: 优先交互元素, 严控单步 screen JSON 体积(避免每步膨胀 8K-15K 字符)。 */
internal const val PHONE_MAX_ELEMENTS = ScreenJson.DEFAULT_COMPACT_MAX_ELEMENTS
internal const val PHONE_MAX_ELEMENTS_CHARS = ScreenJson.DEFAULT_COMPACT_MAX_CHARS
/** 一次全量屏幕之后最多接几次差异。 */
private const val MAX_CHAIN_DIFFS = 5
/** 写操作后读屏前等界面稳定的上限; 端口动作已等过变化时缩短至 250ms 避免双重长等。 */
private const val INLINE_SETTLE_MS = 1500L
private const val FAST_INLINE_SETTLE_MS = 250L
/** 截图与 UI 树并行采集单次超时上限; 超时后降级为纯视觉模式。 */
internal const val CAPTURE_TIMEOUT_MS = 2_500L
/** OCR 是读屏补充，不能无限期挡住下一次模型调用。 */
private const val OCR_WAIT_MS = 2000L
/** 树不够用时屏上文字就是主要材料:多等一会儿(端口要先等画面停稳再认)。 */
private const val OCR_WAIT_POOR_MS = 5000L
/** 不可逆判定要按 ref 所属的那次读屏找元素,留最近几次。 */
private const val RECENT_SNAPSHOTS = 8
/** 记住多少个发出过的 snapshotId。 */
private const val ISSUED_MEMORY = 256
/** 结果里「到上限了」那句话最多留这么长。 */
private const val LIMIT_TEXT_MAX = 120
/** 一次就读到空树时等这么久再重读一次:窗口刚切走、正在重绘、无障碍还没吐出节点,都会让这一屏暂时是空的。 */
private const val BLANK_RETRY_MS = 300L

/** find_visually 找到的一个点:找的是什么、给的原文、视觉模型看到的字;不可逆判定都要看。[unverified]:只靠看图、没有佐证。 */
internal class Located(val target: String, val text: String?, val seen: String?, val unverified: Boolean = false)

/**
 * 一块屏的读屏状态:稳定编号、模型最近拿到的屏幕与差异链、最近几次读屏、看图找到的点。每块屏一份,
 * 那一套屏幕工具只用自己的这份;画面编号与回看几块屏共用([shots])。
 */
internal class ScreenSession(
    val surface: Surface,
    stableRefs: Boolean,
    private val visionEnabled: Boolean,
    private val recordFrames: Boolean,
    /** 最近一次读到的界面文字(几块屏共用);动作之后读到的和它一样就不再记一遍。 */
    private val lastRead: () -> String?,
    val shots: Shots,
    vision: VisionService? = null,
    private val adaptiveVision: Boolean = false,
    onDemandVision: OnDemandVisionRuntime? = null,
) {
    /** 手机模型结果按精简预算截断(优先保留可交互控件);网页沿用原有预算。 */
    private val modelElementsLimit get() = if (surface.id == "phone") PHONE_MAX_ELEMENTS else MAX_ELEMENTS
    val screen: ScreenPort get() = surface.screen
    private var textOnlyDepth = 0
    private val visionRuntime = onDemandVision?.takeIf { surface.id == "phone" }
    private val visualRouter = visionRuntime?.let { OnDemandVision(it) }
    val usesOnDemandVision get() = visualRouter != null

    /** Captures the classified screen without falling back to a locally recorded playback frame. */
    suspend fun captureOnDemandFrame(expected: ScreenSnapshot): ByteArray? {
        if (textOnlyDepth > 0 || !SensitiveActionRules.cloudCaptureAllowed(expected)) return null
        return withTimeoutOrNull(CAPTURE_TIMEOUT_MS) {
            screenAttempt {
                if (screen.isProtected()) return@screenAttempt null
                val frame = screen.screenshotForExternalModel(expected) ?: return@screenAttempt null
                val after = screen.peek()
                frame.takeIf { !screen.isProtected() && SensitiveActionRules.cloudCaptureAllowed(after) &&
                    SensitiveActionRules.signature(after) == SensitiveActionRules.signature(expected) }
            }
        }
    }

    /**
     * One advisory lookup on an already registered snapshot. A match never dispatches a gesture.
     * Explicitly declared image-only goals can require sight even when a similarly named element exists.
     */
    suspend fun visionLookup(
        target: String,
        label: String? = null,
        expected: ScreenSnapshot? = null,
        candidateCount: Int? = null,
        imageContent: Boolean = false,
        textActionFailed: Boolean = false,
    ): JsonObject? {
        val router = visualRouter ?: return null
        val s = expected ?: lastSnapshot?.takeUnless { stale } ?: screenAttempt { snapshot() } ?: return null
        if (lastSnapshot !== s || s.protected) return null
        val exact = (label ?: target).trim().takeIf(String::isNotEmpty)?.let { wanted ->
            s.elements.filter { !it.secret && it.name.trim().equals(wanted, ignoreCase = true) &&
                (it.clickable || it.editable) && UiStates.DISABLED !in it.states }
        }.orEmpty()
        val unique = exact.singleOrNull()
        if (unique != null && candidateCount == null && !textActionFailed && !imageContent) {
            // A cached match must still describe the live page; this check never uses pixels.
            val expectedSig = SensitiveActionRules.signature(s) ?: return null
            val live = withTimeoutOrNull(1_200L) { peek() } ?: return null
            if (lastSnapshot !== s || SensitiveActionRules.signature(live) != expectedSig) return null
            return buildJsonObject {
                put("found", true)
                put("source", "elements")
                put("ref", unique.ref)
                put("snapshotId", s.snapshotId)
                put("seen", unique.name)
                put("x", normalize(unique.centerX, s.width)); put("y", normalize(unique.centerY, s.height))
            }
        }
        val trigger = visionTrigger(
            uniqueText = unique != null && candidateCount == null,
            candidateCount = candidateCount ?: exact.size,
            unlabeledIcon = s.elements.any { it.clickable && it.name.isBlank() } || treeBlind(s),
            imageContent = imageContent,
            textActionFailed = textActionFailed,
        ) ?: return null
        val sig = SensitiveActionRules.signature(s) ?: return null
        if (!SensitiveActionRules.cloudCaptureAllowed(s) || SensitiveActionRules.classify(s, unique, null, target) != null) return null
        suspend fun stillSafe(): Boolean {
            if (lastSnapshot !== s || screen.isProtected()) return false
            val beforeSend = peek() ?: return false
            return lastSnapshot === s && SensitiveActionRules.signature(beforeSend) == sig &&
                SensitiveActionRules.cloudCaptureAllowed(beforeSend)
        }
        var measured: JsonObject? = null
        val answer = router.find(s.snapshotId, target, trigger, ::stillSafe,
            capture = { screen.screenshotForExternalModel(s) },
            candidates = { png ->
                // Use the exact captured frame for visual icon detection, never fetch a second frame.
                val icons = screenAttempt { screen.detectIconBoxes(png) }.orEmpty()
                SomAnnotator.merge(s.elements, emptyList(), icons)
            },
            report = { capture, draw, api ->
                measured = buildJsonObject {
                    put("capture_ms", capture); put("som_draw_ms", draw); put("vlm_api_ms", api)
                }
            })
        return buildJsonObject {
            measured?.let { put("visionTiming", it) }
            if (answer == null) {
                put("found", false)
                put("reason", "vision_unavailable_or_snapshot_used")
                put("message", "Use the latest text tree or local OCR; do not immediately repeat the same visual request.")
            } else {
                val (match, boxes) = answer
                val box = boxes.firstOrNull { it.id == match.id }
                put("found", match.status == VisionStatus.MATCHED)
                put("source", "som_vision")
                put("snapshotId", s.snapshotId)
                put("visionMatch", buildJsonObject {
                    put("id", match.id?.let(::JsonPrimitive) ?: JsonNull)
                    put("status", match.status.name); put("pageRelevance", match.pageRelevance); put("confidence", match.confidence)
                })
                if (box != null) {
                    put("x", box.normCenterX); put("y", box.normCenterY)
                    put("box", JsonArray(box.bounds.map(::JsonPrimitive)))
                    box.ref?.takeIf { id -> s.elements.any { it.ref == id && (it.clickable || it.editable) } }?.let { put("ref", it) }
                    put("unverified", true)
                    put("note", "Advisory location only; verify the target and current page before acting.")
                } else if (match.status == VisionStatus.NEED_SCROLL) {
                    put("message", "No current element is available. Recheck the page and scroll only if that fits the task.")
                }
            }
        }
    }

    /** 复合手机命令内部只留文字与状态,图片需要时再由模型请求。 */
    suspend fun <T> textOnly(block: suspend () -> T): T {
        textOnlyDepth++
        try { return block() } finally { textOnlyDepth-- }
    }

    val stabilizer = if (stableRefs) RefStabilizer(surface.family.snapshotPrefix) else null
    /** 模型最近一次拿到的屏幕(observe 或写操作结果里的 screen),差异的 base。 */
    private var shown: ModelSnapshot? = null
    /** 最近一次全量屏幕及其后各次差异的 snapshotId:差异要靠这整条链才看得懂,缺一条就发全量。 */
    private val chain = mutableListOf<String>()
    /** 模型此刻还看得到的读屏 snapshotId;null 表示循环还没告诉过(都看得到)。 */
    var visible: Set<String>? = null
    var lastSnapshot: ScreenSnapshot? = null
    // Internal target lookups may replace the port snapshot without publishing a new ref.
    private var refSource: ScreenSnapshot? = null
    val recentSnapshots = ArrayDeque<ScreenSnapshot>()
    val readAt = mutableMapOf<String, Long>()
    /** 这块屏发出过的 snapshotId(比 [RECENT_SNAPSHOTS] 长:模型可能拿很早的编号来用)。 */
    private val issued = object : LinkedHashMap<String, Unit>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?) = size > ISSUED_MEMORY
    }

    /** find_visually 在这块屏上找到的点(@vN);这块屏上任何写操作后清空。 */
    val located = LocateRegistry()
    val locatedInfo = mutableMapOf<String, Located>()
    /** 上次写操作之后看过 describe:这期间的坐标点击按看图得来的点对待。 */
    var described = false
    val locator = vision?.takeUnless { usesOnDemandVision }?.let { Locator(screen, it, located, surface.family) }
    val tapBlacklist = TapBlacklist()
    var lastSomBoxes: List<com.wangzan101.mika.core.screen.vision.SomBox> = emptyList()
    private var lastVisualSnapshotId: String? = null
    private var lastSomDelivered: Boolean = false

    fun hasFreshVisualScreen(): Boolean =
        visionEnabled && !stale && lastVisualSnapshotId != null && lastSnapshot?.snapshotId == lastVisualSnapshotId

    fun hasFreshSomScreen(): Boolean = hasFreshVisualScreen() && lastSomDelivered

    fun clearLocated() {
        located.clear()
        locatedInfo.clear()
        described = false
        lastVisualSnapshotId = null
        lastSomDelivered = false
    }

    /** 用户接管交回控制权后清空旧屏幕快照、定位编号与滞后链路，强制下次动作前先观测最新屏幕。 */
    fun invalidateAfterTakeover() {
        clearLocated()
        tapBlacklist.clear()
        lastSomBoxes = emptyList()
        clearPrimed()
        lastSnapshot = null
        recentSnapshots.clear()
        readAt.clear()
        shown = null
        chain.clear()
        stale = true
    }

    private var accessRevision = screen.appAccess.current().revision

    suspend fun checkAppAccess(current: Boolean = true) {
        val state = screen.appAccess.current()
        if (state.revision != accessRevision) {
            clearLocated()
            tapBlacklist.clear()
            lastSomBoxes = emptyList()
            clearPrimed()
            lastSnapshot = null
            recentSnapshots.clear()
            readAt.clear()
            shown = null
            chain.clear()
            stale = true
            accessRevision = state.revision
        }
        if (current) screen.checkAppAccess()
    }

    /** 这个 snapshotId(读屏的,或看图找到的点的)是这块屏发出的。 */
    fun owns(snapshotId: String): Boolean = snapshotId in issued || located.has(snapshotId)

    /** 这块屏读过几次屏(登记编号的读);判效果时据此知道动作之后有没有读过。 */
    var reads = 0
        private set

    /**
     * 模型手里的最近一屏已经过时:动作之后界面变了,而结果里没有带回动作之后的屏幕。下次读屏前一直为 true。
     */
    var stale = false
        private set

    /** Mika 自己动过这块屏(停留里轻轻滚了几下):模型手里那一屏的位置已不准,标成过时。 */
    fun movedByMika() { stale = true }

    /**
     * 读一屏并登记编号。[internal]:不是给模型看的(按描述找目标时),模型手里那屏过没过时照旧;
     * 端口原样的这一屏留作接着那个动作的「动作前」([probe] 用它,不再读一次)。
     * 一次就读到空树时会等 [BLANK_RETRY_MS] 再读一次,用读到内容的那一次:瞬时读不到不该被当成这一屏真的空。
     */
    suspend fun snapshot(internal: Boolean = false): ScreenSnapshot = screen.snapshot().let { first ->
        // 一次就读到空树:稍等再读一次,两次都空才交给判定。瞬时读不到不该让整屏被判 unusable 而赶模型去整页 OCR。
        val second = if (blankTree(first)) {
            delay(BLANK_RETRY_MS)
            screenAttempt { screen.snapshot() }
        } else null
        (if (second != null && !blankTree(second)) second else first).let { p ->
            (stabilizer?.next(p)?.screen ?: p).also { primed = if (internal) it.snapshotId to p else null }
        }
    }.also {
        reads++
        if (!internal) {
            stale = false
            refSource = it
        }
        lastSnapshot = it
        recentSnapshots.addLast(it)
        readAt[it.snapshotId] = System.currentTimeMillis()
        issued[it.snapshotId] = Unit
        while (recentSnapshots.size > RECENT_SNAPSHOTS) recentSnapshots.removeFirst().snapshotId.let { id -> readAt.remove(id) }
    }

    /** 已观察到正常登录态界面的手机 App 包名: 任务中途若突然跳回登录墙, 说明大概率被风控踢登。 */
    private val seenLoggedInApps = mutableSetOf<String>()

    /** 检测手机 App 是否遭遇风控提示或任务中途意外掉线回登录页, 防止自动循环一键登录/短信登录加重风控。 */
    internal fun sessionKickHint(s: ScreenSnapshot, ocr: List<VisibleTextLine>?): String? {
        if (surface.id != "phone" || s.protected) return null
        val pkg = s.packageName ?: return null
        val texts = buildList {
            for (e in s.elements) if (e.name.isNotBlank()) add(e.name)
            ocr?.forEach { if (it.text.isNotBlank()) add(it.text) }
        }
        if (texts.isEmpty()) return null
        val notice = ScreenDiagnosis.loginOrRiskNotice(texts)
        if (notice == null) {
            if (s.elements.count { it.name.isNotBlank() } >= 5) seenLoggedInApps += pkg
            return null
        }
        val (reason, hit) = notice
        if (reason == "captcha") {
            return "Risk-control or verification challenge detected ($hit) in $pkg. Stop automated actions immediately and call hand_to_user(reason=\"captcha\") instead of retrying in a loop."
        }
        if (reason == "login" && pkg in seenLoggedInApps) {
            return "Unexpected mid-task logout detected ($hit) in $pkg after it was already logged in (likely triggered by app anti-bot/risk control). Do NOT retry one-tap login, phone_sms_login, or relaunching in a loop; call hand_to_user(reason=\"login\") immediately so the user can sign in safely."
        }
        return null
    }

    /** 这一屏的树里一个带名字的元素都没有:多半是刚切走/正在重绘/节点还没吐出来,值得再读一次。 */
    private fun blankTree(s: ScreenSnapshot): Boolean {
        if (s.protected) return false
        // 窗口读不到(unreadableApp)不重试:那是无障碍服务或权限层面的持续状态,不是节点还没吐出来,重读也读不到;
        // 把它当瞬时问题会在这个 App 的每一次读屏上白等一次重读。
        if (s.unreadableApp != null) return false
        if (!s.hasWindow) return false
        val named = s.elements.count { it.name.isNotBlank() }
        return s.elements.isEmpty() || (named == 0 && s.elements.size <= 1)
    }

    /** 此刻重新读一屏,不登记编号、不改模型手里的读屏;读不到为 null。 */
    suspend fun peek(): ScreenSnapshot? = screenAttempt { screen.peek() }

    /** Recover an omitted structural ref's snapshot only with direct proof of the same visible UI. */
    suspend fun implicitRefSnapshot(ref: String): String? {
        val before = refSource ?: return null
        // Snapshot-local refs can collide after another read. Never infer without stable refs.
        val stable = stabilizer ?: return null
        val model = stable.latest ?: return null
        if (stale || lastSnapshot !== before || model.snapshotId != before.snapshotId || ref !in model.toPort) return null
        val now = withTimeoutOrNull(1_200L) { peek() } ?: return null
        if (stale || lastSnapshot !== before || stable.latest !== model) return null
        return before.snapshotId.takeIf { sameImplicitRefPage(model.port, now) }
    }

    suspend fun observe(withImage: Boolean, adaptiveImage: Boolean = false, recordFrame: Boolean = true): ToolExecution {
        val wantPrefetchImage = !usesOnDemandVision && textOnlyDepth == 0 && (withImage || adaptiveImage || (recordFrames && recordFrame))
        var captureDegraded = false
        var prefetchedImage: ByteArray? = null
        val s: ScreenSnapshot = if (wantPrefetchImage) {
            coroutineScope {
                val treeDeferred = async {
                    withTimeoutOrNull(CAPTURE_TIMEOUT_MS) { screenAttempt { snapshot() } }
                }
                val shotDeferred = async {
                    withTimeoutOrNull(CAPTURE_TIMEOUT_MS) { screenAttempt { screen.screenshotPng() } }
                }
                val snap = treeDeferred.await()
                val shot = shotDeferred.await()
                prefetchedImage = shot
                if (snap != null) {
                    snap
                } else if (shot != null) {
                    // UI tree capture timed out (>2.5s) or failed: degrade cleanly to pure-vision mode.
                    captureDegraded = true
                    val prev = lastSnapshot
                    ScreenSnapshot(
                        snapshotId = "v${shots.step}_${shots.next()}",
                        packageName = prev?.packageName,
                        elements = emptyList(),
                        width = prev?.width ?: 720,
                        height = prev?.height ?: 1600,
                        hasWindow = true,
                    ).also {
                        reads++
                        stale = false
                        lastSnapshot = it
                        issued[it.snapshotId] = Unit
                    }
                } else {
                    snapshot()
                }
            }
        } else {
            snapshot()
        }
        val (tree, ocr, ocrStatus) = if (captureDegraded) TreeRead(TreeAdequacy.ofTree(s), null, null) else readTree(s)
        val surfaceOrPoor = surface.id == "phone" && !s.protected && s.captureError == null &&
            (tree.poor || com.wangzan101.mika.core.screen.vision.SomAnnotator.isSurfaceOrEmptyTree(s))
        val icons = if (surfaceOrPoor && !usesOnDemandVision) screenAttempt { screen.detectIconBoxes(prefetchedImage) }.orEmpty() else emptyList()
        val somBoxes = if (surfaceOrPoor && (s.elements.isNotEmpty() || !ocr.isNullOrEmpty() || icons.isNotEmpty())) {
            com.wangzan101.mika.core.screen.vision.SomAnnotator.merge(s.elements, ocr.orEmpty(), icons)
        } else emptyList()
        lastSomBoxes = somBoxes
        val imageReason = when {
            captureDegraded -> "tree_timeout_vision_fallback"
            adaptiveImage && tree.poor -> tree.reason
            else -> null
        }
        val sendImage = !usesOnDemandVision && (withImage || imageReason != null || captureDegraded)
        stabilizer?.latest?.let { shown = it; chain.clear(); chain += it.snapshotId }
        val seen = interfaceRead(s, ocr.orEmpty(), somBoxes)
        val (elements, hidden) = if (surface.id == "phone") {
            ScreenJson.elementsCompact(s, PHONE_MAX_ELEMENTS, PHONE_MAX_ELEMENTS_CHARS)
        } else {
            ScreenJson.elements(s, modelElementsLimit)
        }
        val shotId = shots.next()
        val content = okObj {
            val w = s.web
            if (w == null) put("currentApp", s.packageName ?: s.unreadableApp)
            else { put("currentSite", UrlHost.of(w.url)); put("url", w.url); put("title", w.title); put("tabId", w.tabId) }
            w?.dialog?.let { put("dialog", dialogJson(it)) }
            put("snapshotId", s.snapshotId)
            put("screenshotId", shotId)
            if (captureDegraded) put("captureDegraded", "vision_only")
            imageReason?.let { put("imageReason", it) }
            quality(tree)?.let { put("treeQuality", it) }
            ocrStatus?.let { put("ocr", it) }
            put("screenChangedDuringRead", s.changedDuringRead)
            if (s.changedDuringRead) put("note", NOTE_CHANGED_DURING_READ)
            s.opened?.let { put("opened", openedJson(it)) }
            if (s.captureError != null) {
                put("captureError", s.captureError)
                put("hint", HINT_DISPLAY_CAPTURE)
            }
            else if (s.protected) { put("protected", true); put("hint", HINT_PROTECTED) }
            else if (unreadable(s) != null && ocr.isNullOrEmpty() && somBoxes.isEmpty()) {
                put("readable", false)
                // 窗口不可读不等于画面不可用:有截图和视觉定位时,不能把它盖成只能 Back 或交用户。
                put("hint", unreadableHint(s, tree, ocrStatus))
            }
            else if (s.packageName == null && s.elements.isEmpty() && !s.hasWindow && somBoxes.isEmpty()) put("hint", Feedback[surface.family.emptyHint])
            else (sessionKickHint(s, ocr) ?: treeHint(tree, ocrStatus, somBoxes))?.let { put("hint", it) }
            put("viewport", buildJsonObject { put("width", s.width); put("height", s.height) })
            put("elements", elements)
            if (surface.id == "phone" && s.windows.isNotEmpty()) {
                val hierarchy = UiTreeJson.compactWindows(s, visibleElements = elements)
                if (hierarchy.isNotEmpty()) put("tree", hierarchy)
            }
            ocr?.let { put("visibleText", VisibleText.json(it)) }
            if (somBoxes.isNotEmpty()) {
                put("somElements", com.wangzan101.mika.core.screen.vision.SomAnnotator.toJsonArray(somBoxes))
                put("somText", com.wangzan101.mika.core.screen.vision.SomAnnotator.formatStructuredElements(somBoxes))
            }
            if (surface.id == "phone") ScreenMap.json(s, ocr.orEmpty())?.let { put("screenMap", it) }
            val omitted = s.web?.omitted ?: 0
            put("truncated", hidden > 0 || omitted > 0)
            if (omitted > 0) put("omitted", hidden + omitted)
        }
        // 受保护或持续全黑的帧都不给视觉模型;后者仍保留可读控件供降级操作。
        val needFrame = (sendImage && textOnlyDepth == 0) || (recordFrames && recordFrame && textOnlyDepth == 0)
        val png = if (needFrame && !s.protected && s.captureError == null &&
            (!usesOnDemandVision || SensitiveActionRules.cloudCaptureAllowed(s))) {
            prefetchedImage ?: withTimeoutOrNull(CAPTURE_TIMEOUT_MS) { screenAttempt { screen.screenshotPng() } }
        } else null
        // 只有主模型能看图才留图；付款页和普通页面按同一规则处理
        val kept = png?.takeIf { !usesOnDemandVision && (visionEnabled || captureDegraded) }
        shots.remember(Recall(shotId, shots.step, s.packageName, kept, observationText(s, ocr.orEmpty(), somBoxes)))
        val rawImage = png.takeIf { sendImage }
        val image = if (rawImage != null && somBoxes.isNotEmpty()) {
            screenAttempt { screen.annotateSomImage(rawImage, somBoxes) } ?: rawImage
        } else rawImage
        if (image != null) {
            lastVisualSnapshotId = s.snapshotId
            lastSomDelivered = somBoxes.isNotEmpty()
        }
        return ToolExecution(content, image = image, frame = png, imageIds = listOfNotNull(image?.let { shotId }), observations = listOf(seen))
    }

    /**
     * 主模型能看图时此刻屏幕的一帧(原图)和它的 screenshotId,登记进回看。和读屏同样的规则:
     * 受保护页面不截；屏上还没有 App、截不到时为 null。
     */
    /** 本地回放帧：不依赖看图模型，不登记模型截图编号，也不更新读屏状态。 */
    suspend fun playbackFrame(): ByteArray? = kotlinx.coroutines.withTimeoutOrNull(1_000L) {
        if (!recordFrames || textOnlyDepth != 0) return@withTimeoutOrNull null
        screenAttempt {
            screen.checkAppAccess()
            val s = screen.peek()
            if (s.protected || !s.hasWindow || screen.isProtected() ||
                (usesOnDemandVision && !SensitiveActionRules.cloudCaptureAllowed(s))) null else screen.screenshotPng()
        }
    }

    suspend fun currentFrame(): Pair<ByteArray, Int>? {
        if (usesOnDemandVision || !visionEnabled) return null
        val s = screenAttempt { screen.peek() } ?: return null
        if (s.protected || s.captureError != null) return null
        if (s.packageName == null && s.elements.isEmpty() && !s.hasWindow) return null
        val png = screenAttempt { if (screen.isProtected()) null else screen.screenshotPng() } ?: return null
        val shotId = shots.next()
        shots.remember(Recall(shotId, shots.step, s.packageName, png, screenText(s)))
        return png to shotId
    }

    /**
     * 主模型能看图时动作之后发的一屏:画面和元素表必须是同一时刻的,模型按元素表里的 ref/snapshotId 操作,画面只用来看懂。
     * 和 observe 同一套：受保护页面不发画面；屏上还没有 App 时为 null。
     */
    suspend fun currentView(): ToolDispatcher.Glance? {
        if (!visionEnabled && !adaptiveVision) return null
        val peeked = screenAttempt { screen.peek() } ?: return null
        if (peeked.packageName == null && peeked.elements.isEmpty() && !peeked.hasWindow) return null
        if (usesOnDemandVision || textOnlyDepth > 0) {
            val obs = screenAttempt { observe(withImage = false, recordFrame = false) } ?: return null
            val shotId = (obs.content["screenshotId"] as? JsonPrimitive)?.content?.toIntOrNull() ?: return null
            return ToolDispatcher.Glance(JsonObject(obs.content - "ok"), null, shotId, obs.observations)
        }
        if (adaptiveVision) {
            val obs = screenAttempt { observe(withImage = false, adaptiveImage = visionEnabled) } ?: return null
            val shotId = (obs.content["screenshotId"] as? JsonPrimitive)?.content?.toIntOrNull() ?: return null
            return ToolDispatcher.Glance(JsonObject(obs.content - "ok"), obs.image, shotId, obs.observations)
        }
        // 先读元素表(登记 snapshotId),再按这一屏判能不能截:受保护页面不截
        val obs = screenAttempt { observe(withImage = false) } ?: return null
        val s = lastSnapshot ?: return null
        val shotId = (obs.content["screenshotId"] as? JsonPrimitive)?.content?.toIntOrNull() ?: return null
        val png = if (s.protected || s.captureError != null) null else screenAttempt { obs.frame ?: if (screen.isProtected()) null else screen.screenshotPng() }
        // 回看里这一张补上画面
        val recalls = shots.recalls
        if (png != null) {
            recalls.indexOfLast { it.id == shotId }.takeIf { it >= 0 }?.let { i ->
                val r = recalls[i]; recalls[i] = Recall(r.id, r.step, r.app, png, r.elementsText)
            }
            lastVisualSnapshotId = s.snapshotId
            lastSomDelivered = lastSomBoxes.isNotEmpty()
        }
        return ToolDispatcher.Glance(JsonObject(obs.content - "ok"), png, shotId, obs.observations)
    }

    /** 动作成功后附上此刻的一屏(端口在动作里已等过界面变化):元素表放进 screen 字段,画面另附,结果里写上它的 screenshotId。 */
    suspend fun withFrame(r: ToolExecution): ToolExecution {
        val v = currentView() ?: return r
        return r.with(content = JsonObject(r.content + ("screen" to v.content) + ("screenshotId" to JsonPrimitive(v.imageId))), images = listOfNotNull(v.image),
            screenElements = v.content["elements"] as? JsonArray ?: r.screenElements, imageIds = if (v.image != null) listOf(v.imageId) else emptyList(),
            observations = r.observations + v.observations)
    }

    /**
     * 写操作成功后:等界面稳定(上限 [INLINE_SETTLE_MS])再读一屏,和模型上次拿到的屏幕比,差异放进 screen 字段。
     * base 或最近一次全量屏幕模型已看不到时发全量。读不到屏幕就照原样返回动作结果。
     */
    suspend fun withScreen(r: ToolExecution): ToolExecution {
        val cur = try {
            val settleCap = if (r.changed != null) FAST_INLINE_SETTLE_MS else INLINE_SETTLE_MS
            StepTimer.settle { screen.waitStable(settleCap) }
            snapshot()
            stabilizer!!.latest!!
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.rethrowAppAccess()

            return r
        }
        val v = visible
        // 连续差异最多 MAX_CHAIN_DIFFS 次就发一次全量:链越长越难读,压缩时要保留的往返也越多
        val seen = chain.isNotEmpty() && chain.size - 1 < MAX_CHAIN_DIFFS && (v == null || chain.all { it in v })
        val s = cur.screen
        val (tree, ocr, ocrStatus) = readTree(s)
        val shotId = shots.next()
        val diff = if (s.protected) {
            // 受保护页面看不到画面和元素；下一次从全量重新开始
            shown = null; chain.clear()
            buildJsonObject {
                put("snapshotId", cur.snapshotId); put("currentApp", s.packageName); put("full", false)
                put("protected", true); put("hint", HINT_PROTECTED)
                put("screenshotId", shotId)
            }
        } else {
            val d = InterfaceUpdate.between(shown, cur, seen, modelElementsLimit, compact = surface.id == "phone")
            shown = cur
            if (d["full"] == JsonPrimitive(true)) chain.clear()
            chain += cur.snapshotId
            JsonObject(d + ("screenshotId" to JsonPrimitive(shotId)) +
                (ocr?.let { mapOf("visibleText" to VisibleText.json(it)) } ?: emptyMap()) +
                (if (surface.id == "phone") ScreenMap.json(s, ocr.orEmpty())?.let { mapOf("screenMap" to it) } ?: emptyMap() else emptyMap()) +
                (if (s.changedDuringRead) mapOf("note" to JsonPrimitive(NOTE_CHANGED_DURING_READ)) else emptyMap()) +
                (s.opened?.let { mapOf("opened" to openedJson(it)) } ?: emptyMap()) +
                (s.web?.dialog?.let { mapOf("dialog" to dialogJson(it)) } ?: emptyMap()) +
                (quality(tree)?.let { mapOf("treeQuality" to JsonPrimitive(it)) } ?: emptyMap()) +
                (ocrStatus?.let { mapOf("ocr" to JsonPrimitive(it)) } ?: emptyMap()) +
                (s.captureError?.let { mapOf("captureError" to JsonPrimitive(it), "hint" to JsonPrimitive(HINT_DISPLAY_CAPTURE)) } ?:
                    (unreadable(s)?.takeIf { ocr.isNullOrEmpty() }?.let {
                        mapOf("readable" to JsonPrimitive(false), "hint" to JsonPrimitive(unreadableHint(s, tree, ocrStatus)))
                    } ?: (sessionKickHint(s, ocr) ?: treeHint(tree, ocrStatus))?.let { mapOf("hint" to JsonPrimitive(it)) } ?: emptyMap())))
        }
        val text = observationText(s, ocr.orEmpty())
        // 和上一次读到的一样就不再记一遍,免得把较早的读屏挤出去
        val read = if (lastRead() != text) interfaceRead(s, ocr.orEmpty()) else null
        // 和 observe 同样的规则:不可用画面不截;只有主模型能看图才留图回看
        val imageReason = if (adaptiveVision && visionEnabled && tree.poor) tree.reason else null
        val sendImage = !usesOnDemandVision && visionEnabled && (!adaptiveVision || imageReason != null)
        val png = if ((recordFrames || sendImage) && textOnlyDepth == 0 && !s.protected && s.captureError == null &&
            (!usesOnDemandVision || SensitiveActionRules.cloudCaptureAllowed(s))) {
            screenAttempt { screen.screenshotPng() }
        } else null
        val kept = png?.takeIf { !usesOnDemandVision && visionEnabled }
        shots.remember(Recall(shotId, shots.step, s.packageName, kept, text))
        // 旧模式总附画面；分级模式只在元素明显不足时附画面。
        val attach = kept?.takeIf { sendImage && r.images.isEmpty() }
        val shownDiff = if (imageReason == null) diff else JsonObject(diff + ("imageReason" to JsonPrimitive(imageReason)))
        val compactElements = if (surface.id == "phone") {
            ScreenJson.elementsCompact(s, PHONE_MAX_ELEMENTS, PHONE_MAX_ELEMENTS_CHARS).first
        } else {
            ScreenJson.elements(s, modelElementsLimit).first
        }
        return r.with(content = JsonObject(r.content + ("screen" to onSurface(shownDiff))),
            frame = r.frame ?: png?.takeIf { recordFrames }, images = attach?.let { listOf(it) } ?: r.images,
            screenElements = compactElements, imageIds = if (attach != null) listOf(shotId) else r.imageIds).observing(read)
    }

    /** 动作之前的界面状态(不登记编号)和一帧画面,判效果用;读不到的为 null。 */
    class EffectProbe internal constructor(before: ScreenSnapshot?, frame: FrameGrid?) {
        var before: ScreenSnapshot? = before
            internal set
        var frame: FrameGrid? = frame
            internal set
    }

    /** 这次动作前看的那一眼,动作判完效果前留着:动作开始之前 Mika 自己又动过界面时由 [reprobe] 重看。 */
    private var pendingProbe: EffectProbe? = null

    /** 这次动作的效果判完了(或不判了)。 */
    fun probeDone() { pendingProbe = null }

    /**
     * 动作开始之前 Mika 自己动过界面(网页停留里轻轻滚了页面):重看一眼当作动作前的样子,免得把这点滚动算成动作的效果;
     * 模型手里那一屏的位置也已不准,标成过时。没有在等判效果的动作时什么也不做。
     */
    suspend fun reprobe() {
        val p = pendingProbe ?: return
        stale = true
        withTimeoutOrNull(EffectTuning.PROBE_MS) { p.before = peek(); p.frame = grid() }
    }

    /** 刚为按描述找目标读的一屏:给模型的 snapshotId 和端口原样的一屏;被 [probe] 取走或作废前有效。 */
    private var primed: Pair<String, ScreenSnapshot>? = null

    fun clearPrimed() { primed = null }

    /**
     * 动作前看一眼,最多花 [EffectTuning.PROBE_MS];来不及的部分为 null(之后只按端口的事实判)。
     * 动作用的正是刚按描述读的那一屏([snapshotId] 对得上)就用它,不再读一次。
     */
    suspend fun probe(snapshotId: String? = null): EffectProbe {
        val ready = primed?.takeIf { it.first == snapshotId }?.second
        primed = null
        if (ready != null) {
            var frame: FrameGrid? = null
            withTimeoutOrNull(EffectTuning.PROBE_MS) { frame = grid() }
            return EffectProbe(ready, frame).also { pendingProbe = it }
        }
        var before: ScreenSnapshot? = null
        var frame: FrameGrid? = null
        withTimeoutOrNull(EffectTuning.PROBE_MS) { before = peek(); frame = grid() }
        return EffectProbe(before, frame).also { pendingProbe = it }
    }

    private suspend fun grid(): FrameGrid? = screenAttempt { screen.frameGrid() }

    /**
     * 动作成功之后判它对界面状态的实际效果(见 [ActionEffect]),写进结果的 effect 字段,并按效果给提示;结果的 changed 跟着效果走。
     * 动作之后已经读过([readsAtAction] 之后又读过,即结果里带了界面)就用那一份。否则:端口在动作里已等过界面(报了变没变或页面静没静)
     * 就直接看一眼,没等过才等界面稳定(上限 [EffectTuning.SETTLE_MS])。看起来没变时再等 [EffectTuning.RECHECK_MS] 重看一次(异步更新)。
     * 整个判断最多多花 [EffectTuning.BUDGET_MS],到了就按端口的事实下结论。只读界面、取画面,不做任何动作。
     * 界面变了而结果里没有新的界面时,标记模型手里的那份已过时([stale])。
     */
    suspend fun withEffect(
        r: ToolExecution, probe: EffectProbe, verb: Verb, readsAtAction: Int, target: UiElement?, region: List<Int>?, typed: String?,
    ): ToolExecution {
        val c = r.content
        val opened = c["opened"] as? JsonObject
        val port = PortFacts(
            changed = r.changed,
            switchedTo = (c["app_switched"] as? JsonPrimitive)?.content,
            verified = c["verification"] == JsonPrimitive("match"),
            loading = c["settled"] == JsonPrimitive(false),
            onUserScreen = opened?.takeIf { it["onUserScreen"] == JsonPrimitive(true) }?.let { (it["package"] as? JsonPrimitive)?.content },
        )
        val portWaited = r.changed != null || "settled" in c
        val fresh = reads > readsAtAction
        fun judge(after: ScreenSnapshot?, frame: FrameGrid?) = ActionEffect.classify(
            verb, probe.before, after, port, FrameDiff.compare(probe.frame, frame, region), target, typed,
            pressedEnter = c["pressedEnter"] == JsonPrimitive(true), secret = c["secret"] == JsonPrimitive(true),
        )
        var effect: ActionEffect? = judge(null, null)
        var verifiedAfter: ScreenSnapshot? = null
        // 动作之后看到的界面里新出现的「到上限了」的说法(看过两次时任一次有就算:提示条一会儿就消失)
        var limit: String? = null
        withTimeoutOrNull(EffectTuning.BUDGET_MS) {
            if (!fresh && !portWaited) settle(EffectTuning.SETTLE_MS)
            val after = if (fresh) lastSnapshot else peek()
            limit = LimitNotice.find(probe.before, after)
            effect = judge(after, grid())
            verifiedAfter = after
            if (effect?.kind == EffectKind.NoEffect) {
                verifiedAfter = null // An incomplete recheck is not proof of a settled UI.
                // 界面可能是异步更新的:再等一会儿重看一次,仍没变才算没效果
                delay(EffectTuning.RECHECK_MS)
                val again = peek()
                limit = limit ?: LimitNotice.find(probe.before, again)
                effect = judge(again, grid())
                verifiedAfter = again
            }
        }
        // 树读不出点的那一处(只在手机上判:网页没有树够不够用这回事):看不出变化不等于没点上
        val e = effect?.let { judged ->
            if (surface.id != "phone") return@let judged
            val quality = probe.before?.let { TreeAdequacy.ofTree(it).quality } ?: lastTree?.quality
            if (judged.kind == EffectKind.NoEffect && ActionEffect.treeBlind(verb, quality, probe.before, target, region)) judged.copy(treeBlind = true) else judged
        } ?: return r
        if ("screen" !in c && e.kind != EffectKind.NoEffect) stale = true
        val changed = e.kind != EffectKind.NoEffect
        val hint = listOfNotNull(limit?.let { Feedback.format("effect.limit_reached", "text" to it.take(LIMIT_TEXT_MAX)) },
            EffectFeedback.hint(e, verb, portSwitched = "app_switched" in c || opened != null),
            Feedback["effect.stale"].takeIf { stale && e.kind != EffectKind.SmallChange }, (c["hint"] as? JsonPrimitive)?.content)
        val content = JsonObject(c - "hint" + ("effect" to e.toJson()) +
            (if ("changed" in c) mapOf("changed" to JsonPrimitive(changed)) else emptyMap()) +
            (if (verb == Verb.Scroll && e.kind == EffectKind.NoEffect) mapOf("atEnd" to JsonPrimitive(true)) else emptyMap()) +
            (if (stale) mapOf("interfaceStale" to JsonPrimitive(true)) else emptyMap()) +
            (limit?.let { mapOf("limitReached" to JsonPrimitive(it.take(LIMIT_TEXT_MAX))) } ?: emptyMap()) +
            (if (hint.isNotEmpty()) mapOf("hint" to JsonPrimitive(hint.joinToString(" "))) else emptyMap()))
        val beforeSignature = if (surface.id == "phone" && !e.treeBlind) probe.before?.fuseSignature() else null
        val signatures = beforeSignature?.let { before -> verifiedAfter?.fuseSignature()?.let { after -> before to after } }
        val stateDiff = signatures?.let { (before, after) ->
            com.wangzan101.mika.core.screen.StateDiff(before, after, changed || before != after, e.diff?.let {
                com.wangzan101.mika.core.screen.PageDelta(it.added, it.removed, it.moved, it.edited, it.toggled, it.focusMoved)
            })
        }
        val visual = target?.name?.takeIf { it.isNotBlank() && usesOnDemandVision && !changed && verifiedAfter != null &&
            verb == Verb.Tap && !target.secret }?.let { label ->
            val latest = lastSnapshot?.takeIf { SensitiveActionRules.signature(it) == SensitiveActionRules.signature(verifiedAfter) }
                ?: screenAttempt { snapshot(internal = true) }
            if (latest != null && SensitiveActionRules.signature(latest) == SensitiveActionRules.signature(verifiedAfter))
                visionLookup(label, label, expected = latest, textActionFailed = true)
            else null
        }
        val enriched = visual?.let { sight ->
            JsonObject(content + ("visionFallback" to JsonObject(sight - "visionTiming")))
        } ?: content
        val trace = visual?.get("visionTiming")?.let { JsonObject(r.record + ("visionTiming" to it)) } ?: r.record
        return r.with(content = enriched, record = trace, changed = changed, phoneUiSignatures = signatures.takeUnless { changed }, phoneStateDiff = stateDiff)
    }

    /** 最近一次读屏判的树够不够用;判效果时据此说「看不出变化」还是「没点上」。 */
    private var lastTree: TreeCheck? = null

    /**
     * 这一屏的树缺了一块或不能用(只在手机上判,和读屏结果里的 treeQuality 同一口径):光看树判不准时按最近一次读屏(读过屏上文字)的判断。
     * 按描述找输入框在树里找不到时,据此改看图找。
     */
    fun treeBlind(s: ScreenSnapshot): Boolean = surface.id == "phone" &&
        (TreeAdequacy.ofTree(s).quality ?: lastTree?.quality).let { it == TreeQuality.Partial || it == TreeQuality.Unusable }

    private suspend fun settle(ms: Long) {
        screenAttempt { screen.waitStable(ms) }
    }

    /** 读屏前刚从用户主屏挪回来的 App:和动作结果里的 opened 同样的字段,另带那句说明。 */
    private fun openedJson(o: OpenedElsewhere): JsonObject = JsonObject(o.toJson() + ("note" to JsonPrimitive(openedHint(o))))

    /**
     * 前台 App 打开着、窗口却读不到时给模型的说明(不是「没打开」,不要再启动);读得到或不知道前台是谁时为 null。
     */
    private fun unreadable(s: ScreenSnapshot): String? {
        val app = s.unreadableApp ?: return null
        if (s.elements.any { it.meaningful }) return null
        return Feedback.format("unreadable_window", "app" to app)
    }

    /** 窗口不可读但截图可用时,保留「不要重复启动」,后续路线改用这棵树的 OCR/视觉回退。 */
    private fun unreadableHint(s: ScreenSnapshot, tree: TreeCheck, ocrStatus: String?): String {
        val fallback = treeHint(tree, ocrStatus) ?: return unreadable(s)!!
        return Feedback.format("unreadable_window.fallback", "app" to s.unreadableApp!!, "fallback" to fallback)
    }

    /** 这一次读到的界面状态:可读元素的文字、在哪、网页标题、输入框里的字。 */
    private fun interfaceRead(
        s: ScreenSnapshot,
        ocr: List<VisibleTextLine> = emptyList(),
        somBoxes: List<com.wangzan101.mika.core.screen.vision.SomBox> = emptyList(),
    ): Observation {
        val f = inputFields(s)
        val place = s.web?.url?.let(Place::page) ?: s.packageName?.let(Place::app)
        return Observation(ObsKind.Read, observationText(s, ocr, somBoxes), source = surface.id, place = place, title = s.web?.title,
            trust = if (s.web != null) Trust.Untrusted else Trust.Trusted, inputs = InputHints(f.names, f.focused))
    }

    /**
     * 这一屏的树够不够用([TreeAdequacy]),和要补上的屏上文字(OCR,只留树里没有的、去掉认错的行)。
     * 树明显够用、受保护时不读字;判不准时读字再定;树不够用时一定读字:看不到图的主模型靠它,
     * 能看图的主模型也拿它的位置去点,证据账本(回答来源、核查)和 phone_collect 也只能从这里拿到屏上写着什么。
     */
    private suspend fun readTree(s: ScreenSnapshot): TreeRead {
        val tree = TreeAdequacy.ofTree(s)
        if (tree.quality == TreeQuality.Adequate || tree.quality == TreeQuality.Protected) return TreeRead(tree, null, null).also { lastTree = it.tree }
        val (ocr, status) = visibleText(s, if (tree.poor) OCR_WAIT_POOR_MS else OCR_WAIT_MS)
        val checked = TreeAdequacy.withText(tree, ocr)
        lastTree = checked
        // 树不够用、屏上文字也一行没有:照实说为什么,模型才知道该看图找,而不是再读一次
        return TreeRead(checked, ocr, status.takeIf { quality(checked) != null && ocr.isNullOrEmpty() })
    }

    /**
     * 屏上树里没有的文字,和一行也没读到时的原因:empty(画面上没认出字)、illegible(认出的都是认错的)、
     * timeout(时限内没认完)、unavailable(端口给不出:没有画面、画面一直在大变)、failed(识别出错)。
     * 不读(网页、受保护、没窗口)时都为 null。树在读的过程中变了也照样读:字的位置来自画面本身,
     * 端口自己会等画面停稳,认的过程中整页变了会重认。
     */
    private suspend fun visibleText(s: ScreenSnapshot, waitMs: Long): Pair<List<VisibleTextLine>?, String?> {
        val canReadGameOrAppFrame = s.hasWindow || s.unreadableApp != null || s.packageName != null
        if (surface.id != "phone" || s.protected || s.captureError != null || !canReadGameOrAppFrame ||
            (usesOnDemandVision && !SensitiveActionRules.cloudCaptureAllowed(s))) return null to null
        var timedOut = true
        val raw = try {
            withTimeoutOrNull(waitMs) { screen.readVisibleText().also { timedOut = false } }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { e.rethrowAppAccess(); return null to "failed" }
        if (raw == null) return null to if (timedOut) "timeout" else "unavailable"
        if (raw.isEmpty()) return raw to "empty"
        val legible = VisibleText.legible(raw)
        if (legible.isEmpty()) return legible to "illegible"
        return VisibleText.missing(s, legible) to null
    }

    /** 写进读屏结果的 treeQuality:只在手机上、树不够用时写(网页没有屏上文字可补)。 */
    private fun quality(tree: TreeCheck): String? = tree.quality?.takeIf { surface.id == "phone" && tree.poor }?.wire

    /** 树不够用时给模型的说明:屏上文字从哪来、怎么点;配了看图模型时再说没有字的图标怎么找;连字也读不到时说为什么、该怎么找。 */
    private fun treeHint(
        tree: TreeCheck,
        ocrStatus: String? = null,
        somBoxes: List<com.wangzan101.mika.core.screen.vision.SomBox> = emptyList(),
    ): String? = when {
        somBoxes.isNotEmpty() && tree.reason == "surface_or_empty_tree" ->
            "SurfaceView UI tree supplemented by on-device OCR + SoM (${somBoxes.size} clickable boxes in somElements/somText). Tap directly via phone_tap(x=..., y=...) or phone_tap(somId=ID); follow the normal confirmation and safety rules."
        quality(tree) == null -> null
        ocrStatus != null && (locator != null || usesOnDemandVision) -> Feedback.format("tree_poor.no_text.visual", "ocr" to ocrStatus)
        ocrStatus != null -> Feedback.format("tree_poor.no_text", "ocr" to ocrStatus)
        (locator != null || usesOnDemandVision) -> Feedback.format("tree_poor.visual", "tree_poor" to Feedback["tree_poor"])
        else -> Feedback["tree_poor"]
    }

    /**
     * 核查前再看一眼:此刻重新读这块屏(不登记编号,模型手里的 ref 不受影响),[withImage] 时另截一张图(防截屏页面不截);
     * 读到了时再加上能力另给的 [extra](网页正文的开头:读屏只有视口里的元素)。读不到也照样返回(没有观察)。
     */
    suspend fun freshLook(withImage: Boolean, extra: (suspend () -> Observation?)? = null): Look {
        val s = screenAttempt { screen.snapshot() }
        val png = if (withImage && !usesOnDemandVision && s != null && !s.protected && s.captureError == null) {
            screenAttempt { screen.screenshotPng() }
        } else null
        // 树不够用时照样读屏上文字:核查要看的是屏上写着什么
        val seen = s?.let { interfaceRead(it, readTree(it).ocr.orEmpty()) }?.takeIf { it.text.isNotEmpty() }
        val more = if (s != null) extra?.invoke() else null
        return Look(listOfNotNull(seen, more), png, s?.protected == true)
    }

    /** 「在哪」按这块屏的说法报(网页上是站点):和 observe 一样,手机与网页的「在哪」不混。 */
    private fun onSurface(o: JsonObject): JsonObject {
        val key = surface.family.placeKey
        if (key == ScreenFamily.APP_PLACE || ScreenFamily.APP_PLACE !in o) return o
        return JsonObject(o.filterKeys { it != ScreenFamily.APP_PLACE } + (key to (o[ScreenFamily.APP_PLACE] ?: JsonNull)))
    }
}

/** 这一屏输入框(不是提示语、不是密码框)里的字,和有输入焦点的那个;证据账本据此分辨输入框回显、接管时用户填的字。 */
internal fun inputFields(s: ScreenSnapshot): InputFields {
    val fields = s.elements.filter { it.editable && !it.hint && !it.secret && it.name.isNotBlank() }
    return InputFields(fields.map { it.name.replace('\n', ' ') }, fields.firstOrNull { it.focused }?.name?.replace('\n', ' '))
}

internal class InputFields(val names: List<String>, val focused: String?)

/** 一次读屏的树判断、补上的屏上文字,和树不够用而文字一行也没有时的原因(见 ScreenSession.visibleText)。 */
internal data class TreeRead(val tree: TreeCheck, val ocr: List<VisibleTextLine>?, val ocrStatus: String?)

/** 读屏的元素文字,一行一个;第一行是前台 App。没有文字时为空串。密码框里的字不记。 */
internal fun screenText(s: ScreenSnapshot): String {
    val names = s.elements.filter { it.meaningful && it.name.isNotBlank() && !it.secret }.map { it.name.replace('\n', ' ') }
    // 网页标题不在元素里,也是这一屏的事实(页面给的,和元素文字一样是待核对的材料);没有可读元素的网页也照样留着
    val title = s.web?.title?.takeIf { it.isNotBlank() }?.let { "网页标题:${it.replace('\n', ' ')}" }
    val dialog = s.web?.dialog?.let { "网页弹框(${it.kind}):${it.message.replace('\n', ' ')}" }
    if (names.isEmpty() && title == null && dialog == null) return ""
    val where = s.web?.let { "当前网页:${it.url}" } ?: "当前 App:${s.packageName ?: "未知"}"
    return (listOfNotNull(where, title, dialog) + names).joinToString("\n").take(MAX_READ_CHARS)
}

/** 无障碍文字仍是主证据；本机 OCR 与 SoM 框补充游戏/自绘屏幕可见元素。 */
private fun observationText(
    s: ScreenSnapshot,
    ocr: List<VisibleTextLine>,
    somBoxes: List<com.wangzan101.mika.core.screen.vision.SomBox> = emptyList(),
): String {
    val tree = screenText(s)
    val som = somBoxes.takeIf { it.isNotEmpty() }?.let {
        "屏幕元素编号(SoM):\n" + com.wangzan101.mika.core.screen.vision.SomAnnotator.formatStructuredElements(it)
    }.orEmpty()
    val ocrText = ocr.takeIf { it.isNotEmpty() }?.let {
        "屏幕可见文字(OCR):\n" + it.joinToString("\n") { line -> line.text }
    }.orEmpty()
    if (som.isEmpty() && ocrText.isEmpty()) return tree
    return listOf(tree, som, ocrText).filter(String::isNotEmpty)
        .joinToString("\n").take(MAX_READ_CHARS)
}

internal fun toPx(n: Int, size: Int): Int {
    if (size <= 0) return 0
    return (n.coerceIn(0, 999) * (size - 1) / 999.0).roundToInt().coerceIn(0, size - 1)
}

/** 读屏结果里的页面弹框:模型要先用 web_interact 的 dialog 回话,页面才会接着跑。 */
internal fun dialogJson(d: PageDialog): JsonObject = buildJsonObject {
    put("kind", d.kind)
    put("message", d.message.take(PageDialog.MAX_MESSAGE))
    d.defaultText?.let { put("defaultText", it.take(PageDialog.MAX_MESSAGE)) }
    put("hint", Feedback["page_dialog"])
}
