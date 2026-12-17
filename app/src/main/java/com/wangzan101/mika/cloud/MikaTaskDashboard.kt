package com.wangzan101.mika.cloud

import com.wangzan101.mika.ui.components.PaceMikaDialog
import android.app.Activity
import android.os.Build
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.wangzan101.mika.capsule.CapsuleMode
import com.wangzan101.mika.files.ui.FolderGrantPicker
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import com.wangzan101.mika.settings.FeatureFlags
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.core.cloud.CloudConversationTurn
import com.wangzan101.mika.core.cloud.CloudUserRating
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.run.record.RunSummary
import com.wangzan101.mika.record.RunStore
import com.wangzan101.mika.ui.theme.MikaIcons
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class FolderSelection(val text: String, val mode: InputSelection, val session: Any,
                              val started: Long = android.os.SystemClock.elapsedRealtime())

private val Ink @Composable get() = canvasColors.ink
private val Muted @Composable get() = canvasColors.muted
private val Primary @Composable get() = canvasColors.link
private val Tint @Composable get() = canvasColors.soft
private val Line @Composable get() = canvasColors.divider
private val CardShape = RoundedCornerShape(13.dp)
// The cloud cancellation receipt has no device-fence acknowledgement.
private const val CLOUD_CANCEL_RECEIPT = "云端已确认取消，不能据此确认手机已停止。已交给系统的操作结果仍需核对，请勿重复执行。"
internal const val STOP_REQUEST_IN_PROGRESS = "已请求停止，正在核对云端状态。已交给系统的操作可能仍然生效。"
internal fun StopReceipt.description(): String = when (this) {
    StopReceipt.CLOUD_CANCELLED -> CLOUD_CANCEL_RECEIPT
    StopReceipt.REQUESTED -> "本机已收到停止请求，云端取消尚未确认。请核对回执和实际结果，勿重复执行。"
    StopReceipt.NO_MATCH -> "没有找到对应的运行任务，请刷新回执。"
}


@Composable
internal fun MikaTaskDashboard(app: MikaApp, onRun: (String) -> Unit) {
    val view = LocalView.current
    val dark = canvasColors.dark
    DisposableEffect(view, dark) {
        val window = (view.context as? Activity)?.window
        val bars = window?.let { WindowCompat.getInsetsController(it, view) }
        val oldStatus = bars?.isAppearanceLightStatusBars
        val oldNavigation = bars?.isAppearanceLightNavigationBars
        bars?.isAppearanceLightStatusBars = !dark
        bars?.isAppearanceLightNavigationBars = !dark
        onDispose {
            if (oldStatus != null) bars.isAppearanceLightStatusBars = oldStatus
            if (oldNavigation != null) bars.isAppearanceLightNavigationBars = oldNavigation
        }
    }
    val state by app.cloud.state.collectAsState()
    val consentScope = app.cloud.consentScope
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    var access by remember(consentScope) { mutableStateOf(false) }
    var detail by remember(consentScope) { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var notice by remember(consentScope) { mutableStateOf<String?>(null) }
    var unlocking by remember { mutableStateOf(false) }
    val task by app.taskState.state.collectAsState()
    val busy by app.taskState.busy.collectAsState()
    val accessible by ScreenAccessibility.instance.collectAsState()
    val shellBinder by app.phone.hub.shell.collectAsState()
    val shellAlive = V33PlanGesture.isShellAlive(shellBinder)
    val executionReady = accessible != null || shellAlive
    val receipts by app.cloud.receipts.collectAsState()
    val scope = rememberCoroutineScope()
    val device = state.device
    val review by app.cloud.knowledgeReview.collectAsState()
    review?.let { key(it) { KnowledgeConsentPanel(app, it) } }
    val devicePlanner = app.cloud.devicePlanner
    val controller = app.cloud.plans
    val selected by controller.selection.collectAsState()
    val phase by controller.progress.collectAsState()
    val plan = phase?.takeIf { devicePlanner && it.scope == consentScope }
    val planBusy = plan?.let { it.running || it.held || it.state == "STOPPING" } == true
    val recentPlans by controller.history.collectAsState()
    val boundHistory = recentPlans.filter { it.scope == consentScope }
    val current = if (plan == null || planBusy) plan else boundHistory.firstOrNull { it.taskId == plan.taskId } ?: plan
    val recent = (listOfNotNull(current) + boundHistory).distinctBy { it.taskId }
    // Volatile and purpose-bound: a correction cannot silently become a new task.
    val editId = plan?.taskId?.takeIf { planBusy }
    val draft by app.cloud.inputCoordinator.draft.collectAsState()
    var lastDraftScope by remember { mutableStateOf<Pair<String?, String?>>(consentScope to editId) }
    LaunchedEffect(consentScope, editId) {
        val key = consentScope to editId
        if (key != lastDraftScope) {
            lastDraftScope = key
            app.cloud.inputCoordinator.clearDraft()
        }
    }
    val conversationThreads by controller.conversations.threads.collectAsState()
    val activeConvId by controller.conversations.activeConversationId.collectAsState()
    var dialogue by remember(consentScope) { mutableStateOf(emptyList<CloudConversationTurn>()) }
    var answering by remember(consentScope) { mutableStateOf(false) }
    var hiddenId by remember(consentScope) { mutableStateOf<String?>(null) }
    var replayId by remember(consentScope) { mutableStateOf<String?>(null) }
    LaunchedEffect(consentScope, activeConvId, conversationThreads) {
        if (consentScope != null && activeConvId.isNotBlank() && !answering) {
            val restored = controller.conversations.dialogueFor(activeConvId)
            if (restored.isNotEmpty() && dialogue.isEmpty()) {
                dialogue = restored
            }
        }
    }
    val permissions = rememberMikaPermissionReadiness(app)
    val prefs = remember(app) { app.getSharedPreferences("mika_presentation_checks", Context.MODE_PRIVATE) }
    var guide by remember(app) {
        mutableStateOf(!planBusy && !permissions.allReady && !prefs.getBoolean("guide_seen", false))
    }
    var settings by remember { mutableStateOf(false) }
    var legacy by remember(consentScope) { mutableStateOf(false) }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    fun goHome() {
        keyboard?.hide()
        access = false
        settings = false
        legacy = false
        guide = false
        detail = null
        replayId = null
        hiddenId = null
        if (!drawer.isClosed) scope.launch { drawer.close() }
    }
    val homeRequest by app.capsule.requestedHome.collectAsState()
    val requested by app.capsule.requestedDetail.collectAsState()
    LaunchedEffect(homeRequest) {
        homeRequest?.let { id ->
            if (id.isEmpty() || plan?.taskId == id) goHome()
            app.capsule.openedHome(id)
        }
    }
    LaunchedEffect(requested, consentScope, current?.taskId, boundHistory) {
        val id = requested ?: return@LaunchedEffect
        if (recent.any { it.taskId == id }) {
            goHome()
            replayId = id
            app.capsule.openedDetail(id)
        }
    }
    val flags = remember(app) { FeatureFlags.get(app) }
    val islandMode by remember(flags) { flags.capsuleModeChanges() }.collectAsState(flags.capsuleMode())
    val attachFailed by app.capsule.attachFailed.collectAsState()
    val islandEnabled = islandMode != CapsuleMode.Off
    val connected = !refreshing && state.accountReachable == true && device != null
    val islandState = when {
        !islandEnabled -> "已关闭"
        !executionReady -> "待授权"
        attachFailed -> "显示异常"
        else -> "已启用"
    }
    var exportNotice by remember(consentScope) { mutableStateOf<String?>(null) }
    var exportOwner by remember { mutableStateOf<String?>(null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val owner = exportOwner
        exportOwner = null
        if (uri != null && owner != null && owner == consentScope && owner == app.cloud.consentScope) {
            // A deliberately closed set of counters: no account, goal, output, task ID,
            // screenshots, exception strings, raw logs or credentials are exported.
            val report = buildString {
                appendLine("Mika · Android API " + Build.VERSION.SDK_INT)
                appendLine("无障碍连接=" + (accessible != null) + " 灵动岛=" + islandState + " 云端连接=" + connected)
                appendLine("本机可回放任务数=" + boundHistory.size)
                boundHistory.forEach { entry ->
                    appendLine(whenText(entry.startedAt) + " · " + userStatus(entry.state) + " · " + entry.step + " 步")
                }
            }
            scope.launch {
                val saved = withContext(Dispatchers.IO) {
                    runCatching {
                        check(app.cloud.consentScope == owner)
                        checkNotNull(app.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use { it.write(report) }
                    }.isSuccess
                }
                if (owner == app.cloud.consentScope) exportNotice = if (saved) "已导出诊断记录。" else "未能写入，请换一个保存位置。"
            }
        }
    }
    val consentChange by app.cloud.consentBook.revision.collectAsState()
    var consentNotice by remember(consentScope, settings) { mutableStateOf<String?>(null) }
    val consents by produceState<List<KnowledgeConsentBook.Row>?>(emptyList(), settings, consentScope, consentChange) {
        value = if (settings && consentScope != null) app.cloud.consentBook.readFor(consentScope)
            else emptyList()
    }
    LifecycleStartEffect(controller) {
        revision++
        onStopOrDispose {
            // A brief app switch between two provider reads must still end the
            // transient grouped grant. Starting the picker has no live run yet.
            controller.progress.value?.takeIf { it.groupedFolder && (it.running || it.held) }
                ?.let { controller.stop(it.taskId) }
        }
    }
    LaunchedEffect(revision, device?.id) {
        refreshing = true
        try {
            app.cloud.refresh()
        } finally { refreshing = false }
    }
    val liveId = receipts.firstOrNull { it.inProgress }?.taskId
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(revision, device?.id, liveId) {
        if (device == null) return@LaunchedEffect
        app.cloud.refreshReceipts()
        while (liveId != null) {
            delay(4_000)
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) app.cloud.refreshReceipts()
        }
    }
    val localRuns by key(consentScope, devicePlanner) {
        produceState<List<RunSummary>>(emptyList(), !drawer.isClosed, revision, busy) {
            if (!devicePlanner && !drawer.isClosed) value = withContext(Dispatchers.IO) { RunStore(app).list() }
        }
    }
    fun readyFor(goal: String) = !state.stopStorageUnavailable && !state.stopIdentityUnavailable &&
        state.accountReachable == true && !refreshing && !pending && intentSubmissionReady(goal,
        executionReady, busy || liveId != null || planBusy, state.ota.requiresUpgrade())
    fun startOrContinueFromReplay(wish: String) {
        val sent = wish.trim()
        if (sent.isEmpty() || pending || planBusy) return
        notice = null
        if (device == null) {
            replayId = null
            app.cloud.inputCoordinator.updateDraft(sent)
            access = true
            return
        }
        if (!executionReady) {
            replayId = null
            app.cloud.inputCoordinator.updateDraft(sent)
            notice = "内置 Shell 通道与无障碍服务均未就绪，请先激活无线调试或开启无障碍后再继续。"
            guide = true
            return
        }
        if (!selected.mode.permitsDevice) {
            controller.selectMode(InputMode.Control)
        }
        val submission = controller.selection.value
        replayId = null
        keyboard?.hide()
        pending = true
        scope.launch {
            try {
                // If an earlier process kill left a stale RUNNING task on Relay while local
                // execution is idle, cancel the orphan lock automatically before relaunching.
                val orphanId = state.residualTask?.taskId ?: liveId
                if (orphanId != null && !controller.busy) {
                    runCatching { app.cloud.stopTask(orphanId).await() }
                    runCatching { app.cloud.refresh() }
                }
                val result = if (devicePlanner) app.cloud.submitDevicePlan(sent, submission)
                    else app.cloud.submitIntent(sent, dashboardEntry = true)
                notice = if (result == null) {
                    if (devicePlanner) null else "云端已受理。执行进度与最终结果见任务回执。"
                } else {
                    cloudError(result)
                }
            } finally { pending = false }
        }
    }
    fun start(wish: String, again: PlanStatus? = null) {
        val sent = wish.trim()
        if (again != null && (again.scope != app.cloud.consentScope || !devicePlanner ||
                !again.mayRunAgain() || again.goal != wish)) return
        if (pending || planBusy || consentScope != app.cloud.consentScope ||
            !selected.canStart(controller.selection.value)) return
        notice = null
        if (device == null) { app.cloud.inputCoordinator.updateDraft(sent); access = true; return }
        if (!executionReady) { app.cloud.inputCoordinator.updateDraft(sent); guide = true; return }
        if (!readyFor(sent)) {
            val orphanId = state.residualTask?.taskId ?: liveId
            if (orphanId != null && !controller.busy && !planBusy && state.accountReachable == true) {
                startOrContinueFromReplay(sent)
                return
            }
            if (again == null) app.cloud.inputCoordinator.updateDraft(sent)
            notice = "暂时无法提交，请核对连接和当前任务。"
            return
        }
        val submission = selected
        replayId = null
        keyboard?.hide()
        pending = true
        scope.launch {
            try {
                val effectiveGoal = if (again == null && activeConvId.isNotBlank()) {
                    controller.conversations.buildFollowUpGoal(activeConvId, sent)
                } else sent
                val result = if (devicePlanner) app.cloud.submitDevicePlan(effectiveGoal, submission)
                    else app.cloud.submitIntent(effectiveGoal, dashboardEntry = true)
                if (result == null) {
                    if (again == null && draft.trim() == sent) app.cloud.inputCoordinator.clearDraft()
                    notice = if (devicePlanner) null else "云端已受理。执行进度与最终结果见任务回执。"
                } else {
                    notice = cloudError(result)
                }
            } finally { pending = false }
        }
    }
    val islandRequested by controller.dashboardNextRequested.collectAsState()
    val islandReady by controller.nextTaskReady.collectAsState()
    fun converse(text: String) {
        if (pending || answering || planBusy || consentScope != app.cloud.consentScope) return
        if (device == null) { access = true; return }
        if (state.accountReachable != true) { notice = "云端暂时不可用，请稍后重试。"; return }
        if (!PlanPrivacy.validGoal(text)) { notice = "请不要发送密码、验证码或其他私密信息。"; return }
        if (text.codePointCount(0, text.length) > 512) { notice = "请把这条消息精简到 512 字以内。"; return }
        val submission = selected
        val owner = consentScope
        val prior = current?.takeIf { it.taskId != hiddenId && it.verifiedOutcome }
        val history = (dialogue + listOfNotNull(
            prior?.goal?.takeIf { it.isNotBlank() }?.let { CloudConversationTurn("user", it) },
            prior?.message?.takeIf { it.isNotBlank() }?.let { CloudConversationTurn("assistant", it) })
        ).takeLast(6)
        val original = dialogue
        val originalHidden = hiddenId
        dialogue = (history + CloudConversationTurn("user", text)).takeLast(11)
        keyboard?.hide()
        notice = null
        answering = true
        pending = true
        hiddenId = current?.taskId
        scope.launch {
            var handoff = false
            try {
                val result = app.cloud.converseFromHome(text, history, chatOnly = submission.mode == InputMode.Talk)
                if (owner != app.cloud.consentScope) return@launch
                // Only the original user text ever becomes a device goal.
                // The classifier's result is not an execution credential.
                if (result?.needsDevice == true && !submission.allowHandoff(controller.selection.value)) {
                    // Fail closed even against a stale or non-upgraded Relay.
                    dialogue = (dialogue + CloudConversationTurn("assistant",
                        "未操作手机。如需执行，请选择「控手机」并重新发送。")).takeLast(12)
                } else if (result?.needsDevice == true) {
                    dialogue = history
                    pending = false
                    handoff = true
                    start(text)
                } else if (result != null) {
                    dialogue = (dialogue + CloudConversationTurn("assistant", result.answer)).takeLast(12)
                    if (draft.trim() == text) app.cloud.inputCoordinator.clearDraft()
                    if (owner != null) {
                        withContext(Dispatchers.IO) {
                            val cid = activeConvId.ifBlank {
                                controller.conversations.ensureActive(owner) { owner == app.cloud.consentScope }.conversationId
                            }
                            controller.conversations.appendTurn(owner, cid, "user", text) { owner == app.cloud.consentScope }
                            controller.conversations.appendTurn(owner, cid, "assistant", result.answer) { owner == app.cloud.consentScope }
                        }
                    }
                } else {
                    dialogue = original
                    hiddenId = originalHidden
                    notice = "暂时没有取得答复，未在手机上执行操作。"
                }
            } finally {
                answering = false
                if (!handoff) pending = false
            }
        }
    }
    fun dispatch(text: String) {
        if (devicePlanner && selected.mode.permitsDevice && isGroupedFolderWish(text)) {
            notice = "请在主画布选择目录，例如：在我选的目录中新建2组空文件夹，分别1个、2个。合计最多8个。"
            return
        }
        if (!devicePlanner || selected.mode.directDevice) start(text) else converse(text)
    }
    LaunchedEffect(islandRequested, planBusy, state.accountReachable, refreshing, executionReady, consentScope,
        pending, guide, settings, access, busy, liveId, selected) {
        if (!islandRequested || planBusy || pending || guide || settings || access || !devicePlanner ||
            device == null || busy || liveId != null || refreshing || state.accountReachable != true || selected.mode.directDevice && !executionReady)
            return@LaunchedEffect
        consentScope?.let { owner -> controller.takeIslandTaskOnDashboard(owner)?.let { dispatch(it) } }
    }
    // No saved state: activity recreation or identity change invalidates the request.
    var choosing by remember(consentScope) { mutableStateOf<FolderSelection?>(null) }
    val picker = rememberLauncherForActivityResult(remember { FolderGrantPicker(write = true) }) { result ->
        val request = choosing
        choosing = null
        if (request != null) scope.launch {
            try {
                if (result == null) {
                    notice = "未选择目录，未执行。"
                    return@launch
                }
                val resumed = withTimeoutOrNull(3_000) {
                    lifecycle.currentStateFlow.first { it == androidx.lifecycle.Lifecycle.State.RESUMED }
                }
                if (resumed == null || request.session !== app.cloud.screenIdentity() ||
                    android.os.SystemClock.elapsedRealtime() - request.started !in 0L..120_000L ||
                    !request.mode.canStart(controller.selection.value) ||
                    request.text != app.cloud.inputCoordinator.draft.value.trim() ||
                    controller.busy || state.ota.requiresUpgrade()) {
                    notice = "选择已失效，未执行。"
                    return@launch
                }
                val tree = SafFolderTree(app, result.first, result.second, request.session)
                val error = app.cloud.submitDevicePlan(request.text, request.mode, tree)
                if (error != null) notice = cloudError(error)
                else if (app.cloud.inputCoordinator.draft.value.trim() == request.text) app.cloud.inputCoordinator.clearDraft()
            } finally { pending = false }
        } else pending = false
    }
    fun send() {
        val text = draft.trim()
        if (text.isEmpty()) return
        if (!planBusy && devicePlanner && selected.mode.permitsDevice && picksFolder(text)) {
            val session = app.cloud.screenIdentity()
            if (session == null || !readyFor(text) || !selected.canStart(controller.selection.value)) {
                notice = "请检查云端连接、设备授权和当前任务。"
                return
            }
            keyboard?.hide()
            notice = null
            replayId = null
            pending = true
            choosing = FolderSelection(text, selected, session)
            try { picker.launch(Unit) } catch (_: Exception) {
                choosing = null
                pending = false
                notice = "无法打开系统目录选择器，未执行。"
            }
            return
        }
        if (!planBusy) { dispatch(text); return }
        keyboard?.hide()
        val batchMarker = plan?.folderWindow
        if (plan != null && batchMarker != null) {
            if (controller.holdFolder(plan.taskId, batchMarker) &&
                controller.answerFolder(plan.taskId, batchMarker, text)) {
                app.cloud.inputCoordinator.clearDraft()
                notice = null
            } else notice = "未修改。只能减少未做数量、取消未开始组或追加一组；也可以按现状结单。"
            return
        }
        if (plan != null && (plan.running || plan.canResume) && plan.scope == app.cloud.consentScope &&
            controller.amend(plan.taskId, text)) {
            app.cloud.inputCoordinator.clearDraft()
            notice = null
        } else notice = "未能提交补充，请核对内容与任务状态。"
    }
    fun newTask() {
        if (pending || planBusy || liveId != null || busy) {
            notice = "请先结束当前任务，再新建任务。"
            return
        }
        keyboard?.hide()
        hiddenId = current?.taskId
        dialogue = emptyList()
        app.cloud.inputCoordinator.clearDraft()
        notice = null
        val owner = consentScope
        if (owner != null) {
            scope.launch(Dispatchers.IO) {
                controller.conversations.createNew(owner) { owner == app.cloud.consentScope }
            }
        }
    }
    LaunchedEffect(editId) { if (editId != null) notice = null }
    val decisions = consents.orEmpty().filter {
        it.scope == consentScope && it.state != KnowledgeConsentBook.State.REVOKED
    }.groupBy { it.task }
    exportNotice?.let { message ->
        AlertDialog(onDismissRequest = { exportNotice = null }, text = { Text(message) },
            confirmButton = { PaceMikaDialog(); TextButton(onClick = { exportNotice = null }) { Text("知道了") } })
    }
    if (access) {
        CloudAccessSettings(onBack = { access = false; revision++ })
        return
    }
    if (legacy && consentScope != null) {
        BackHandler { legacy = false }
        LazyColumn(Modifier.fillMaxSize().background(canvasColors.surface).safeDrawingPadding(),
            contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item { Heading("历史授权与撤销", "返回") { legacy = false } }
            if (decisions.isEmpty() && consents != null) item { Text("没有待管理的历史授权。", color = Muted) }
            if (consents == null) item { Text("无法读取本机数据用途回执。请勿据此认定已撤销。") }
            consentNotice?.let { item { Text(it) } }
            items(decisions.keys.toList(), key = { "consent:" + it }) { id ->
                val status = when {
                    decisions[id].orEmpty().any { it.state == KnowledgeConsentBook.State.REVOKE_PENDING } -> "撤销待确认"
                    decisions[id].orEmpty().any { it.state == KnowledgeConsentBook.State.UNCONFIRMED } -> "授权待核对"
                    else -> "回执与撤销"
                }
                ActionRow(MikaIcons.Doc, "任务尾号 " + id.takeLast(8), status) {
                    // A cached, offline "running" receipt is not proof that the
                    // phone is still busy and must not mask local withdrawal.
                    if (pending || busy || planBusy) {
                        consentNotice = "请先停止正在执行的任务。"
                    } else {
                        consentNotice = null
                        pending = true
                        scope.launch {
                            try {
                                if (!app.cloud.manageKnowledge(id, consentScope))
                                    consentNotice = "账户、任务或权限状态有变化，请重新核对。"
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                consentNotice = "权限状态无法核对，请勿视为已撤销。"
                            } finally { pending = false }
                        }
                    }
                }
            }
        }
        return
    }
    if (guide || settings) {
        MikaPermissionsCenter(app, guide,
            onBack = {
                if (guide) prefs.edit().putBoolean("guide_seen", true).apply()
                guide = false
                settings = false
            },
            onDiagnostics = {
                if (consentScope == null) exportNotice = "请先连接设备。"
                else {
                    exportOwner = consentScope
                    export.launch("Mika-diagnostics.txt")
                }
            },
            onConnection = { access = true },
            onLegacy = if (decisions.isNotEmpty() || consents == null) ({ legacy = true }) else null,
        )
        return
    }
    val replay = recent.firstOrNull { it.taskId == replayId }
    if (replay != null) {
        BackHandler { replayId = null }
        val liveCheckpoint = replay.currentCheckpoint(plan)
        val canRelaunch = !pending && !planBusy && replay.goal.isNotBlank() && !replay.groupedFolder
        MikaCanvasReplay(
            replay,
            again = canRelaunch,
            resume = liveCheckpoint || canRelaunch,
            onBack = { replayId = null },
            onRepeat = { startOrContinueFromReplay(replay.goal) },
            onResume = {
                if (replay.currentCheckpoint(controller.progress.value) && replay.scope == app.cloud.consentScope) {
                    if (!executionReady) {
                        replayId = null
                        notice = "内置 Shell 通道与无障碍服务均未就绪，请先激活无线调试或开启无障碍后再继续。"
                        guide = true
                    } else {
                        goHome()
                        controller.resume(replay.taskId)
                    }
                } else {
                    // Process was killed or task failed without an in-memory held checkpoint:
                    // transparently clear any orphan lock and continue from the current live screen.
                    val base = replay.goal.removeSuffix("（从当前手机页面继续，勿重复已完成项）").trim()
                    val cont = "$base（从当前手机页面继续，勿重复已完成项）"
                    startOrContinueFromReplay(if (cont.length <= 500) cont else base)
                }
            },
            onContinueSession = if (!planBusy && !pending) ({
                scope.launch {
                    val thread = withContext(Dispatchers.IO) {
                        controller.conversations.openForTask(replay) { replay.scope == app.cloud.consentScope }
                    }
                    replayId = null
                    hiddenId = current?.taskId
                    dialogue = thread.turns.takeLast(12).map { CloudConversationTurn(it.role, it.text) }
                    if (thread.draft.isNotBlank()) app.cloud.inputCoordinator.updateDraft(thread.draft)
                }
            }) else null,
        )
        return
    }
    detail?.let { id ->
        val item = receipts.find { it.taskId == id }
        val revisionOfFence by app.cloud.localStopRevision.collectAsState()
        val fence by key(consentScope, id) {
            produceState<CloudStopFence.Readback?>(null, item?.status, revisionOfFence, state.stopStorageUnavailable) {
                value = if (consentScope == null || item == null || state.stopStorageUnavailable) null
                    else app.cloud.localStopReadback(id, consentScope)
            }
        }
        LaunchedEffect(id) { app.cloud.refreshKnownReceipt(id) }
        var acting by remember(id) { mutableStateOf(false) }
        var info by remember(id) { mutableStateOf<String?>(null) }
        fun act(message: String, action: suspend () -> String?) {
            if (acting) return
            acting = true
            scope.launch {
                try { info = action()?.let(::cloudError) ?: message }
                finally { acting = false }
            }
        }
        AlertDialog(onDismissRequest = { detail = null }, title = { Text("任务回执") },
            text = { Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (item == null) Text("此回执当前不可用。") else {
                    SelectionContainer { Text("状态：${userStatus(item.status)}\n任务 ID：${item.taskId}\n本机收到：${whenText(item.receivedAtMs)}\n最后核对：${whenText(item.checkedAtMs)}" +
                        if (item.refreshUnavailable) "（暂时无法刷新）" else "") }
                    receiptSummary(item.publicSummary)?.let { Text(it) }
                    if (item.status == "CANCELLED" && info != CLOUD_CANCEL_RECEIPT) Text(CLOUD_CANCEL_RECEIPT)
                    if (!state.stopStorageUnavailable) fence?.let {
                        Text("本机已持久记录禁止重新领用此任务，不代表系统操作已结束。")
                        if (it.receiptStored)
                            Text("云端已签收本机禁止重领的记录；已交给系统的操作结果仍须核对。")
                        if (it.uncertainMovements > 0)
                            Text("仍有 ${it.uncertainMovements} 项导航结果未确定，请核对实际页面，勿重复执行。")
                    }
                    if (item.guardEvents.isNotEmpty()) {
                        Text(if (item.guardCount > item.guardEvents.size) "设备安全记录（最近 ${item.guardEvents.size} 条，共 ${item.guardCount} 条）"
                            else "设备安全记录（${item.guardEvents.size} 条）")
                        item.guardEvents.forEach { e ->
                            // The raw verdict is retained for audit; category has only an allowlisted localized description.
                            Text("第 ${e.step} 步 · ${guardLabel(e.category)} · ${e.verdict}", fontSize = 12.sp)
                        }
                    }
                    if (item.inProgress) {
                        TextButton(onClick = {
                            val stop = app.cloud.stopTask(id)
                            acting = true
                            info = STOP_REQUEST_IN_PROGRESS
                            scope.launch {
                                try { info = stop.await().description() }
                                finally { acting = false }
                            }
                        }, enabled = !acting) { Text("停止任务") }
                    } else if (item.userFeedback == null) {
                        Text("这次结果符合你的预期吗？")
                        Row {
                            TextButton(onClick = { act("反馈已收到") { app.cloud.rateTask(id, CloudUserRating.Completed) } }, enabled = !acting) { Text("已完成") }
                            TextButton(onClick = { act("反馈已收到") { app.cloud.rateTask(id, CloudUserRating.NotAsExpected) } }, enabled = !acting) { Text("未达到预期") }
                        }
                    } else Text("你的反馈：" + if (item.userFeedback == CloudUserRating.Completed.wireValue) "已完成" else "未达到预期")
                }
                info?.let { Text(it) }
            } }, confirmButton = { PaceMikaDialog(); TextButton(onClick = { detail = null }) { Text("关闭") } })
    }

    fun fromDrawer(action: () -> Unit) {
        scope.launch { drawer.close(); action() }
    }
    BackHandler(enabled = !drawer.isClosed) { scope.launch { drawer.close() } }
    ModalNavigationDrawer(
        drawerState = drawer, scrimColor = Color.Black.copy(alpha = .32f),
        drawerContent = {
            CanvasDrawer(onNew = { fromDrawer(::newTask) }, onSettings = { fromDrawer { settings = true } }) {
                if (recent.isEmpty() && receipts.isEmpty() && localRuns.isEmpty()) {
                    item { Text("还没有任务记录", color = Muted, fontSize = 14.sp, modifier = Modifier.padding(12.dp)) }
                }
                items(recent, key = { "native:" + it.taskId }) { entry ->
                    CanvasDrawerRow(entry.canvasTitle(), current = entry.taskId == current?.taskId && planBusy) {
                        fromDrawer { replayId = entry.taskId }
                    }
                }
                items(receipts, key = { "receipt:" + it.taskId }) { receipt ->
                    CanvasDrawerRow(userStatus(receipt.status) + " · " + whenText(receipt.receivedAtMs)) {
                        fromDrawer { detail = receipt.taskId }
                    }
                }
                items(localRuns, key = { "local:" + it.id }) { run ->
                    CanvasDrawerRow(CloudDisplay.text(run.goal, "本机任务")) { fromDrawer { onRun(run.id) } }
                }
            }
        },
    ) {
        val shown = current?.takeIf { planBusy || it.taskId != hiddenId }
        val length = draft.trim().let { it.codePointCount(0, it.length) }
        val limit = if (planBusy || devicePlanner) 512 else CloudApi.MAX_INTENT
        val message = when {
            state.stopStorageUnavailable -> cloudError("E_STORAGE_UNAVAILABLE")
            state.stopIdentityUnavailable -> cloudError("E_STOP_IDENTITY_UNAVAILABLE")
            length > limit -> "要求超过 $limit 字，请精简后再提交。"
            notice != null -> notice
            planBusy && plan?.folderWindow != null ->
                "可输入「第2组改为1个」「取消第2组」「再加1组3个」或「按现状结单」。"
            !planBusy && devicePlanner && selected.mode.permitsDevice && folderGroups(draft) != null ->
                "发送后选本机目录，按组依次创建 Mika-随机值-序号。每次操作前可暂停修改分组。"
            !planBusy && devicePlanner && selected.mode.permitsDevice && folderCount(draft) != null ->
                "发送后请选择本机目录。新文件夹命名为 Mika-随机值-序号，不覆盖已有文件。"
            liveId != null && liveId == state.fencedTaskId -> cloudError("TASK_FENCED")
            !planBusy && state.error != null -> cloudError(state.error!!)
            else -> null
        }
        val editing = if (planBusy) plan != null && (plan.running || plan.canResume) else !pending
        Column(Modifier.fillMaxSize().background(canvasColors.surface).safeDrawingPadding()) {
            CanvasTopBar(
                title = shown?.canvasTitle() ?: dialogue.firstOrNull { it.role == "user" }?.text?.take(24), ready = permissions.allReady,
                onMenu = { keyboard?.hide(); scope.launch { drawer.open() } },
                onStatus = {
                    keyboard?.hide()
                    if (shown != null) replayId = shown.taskId else guide = true
                },
            )
            if (islandReady && !islandRequested && !planBusy && !pending) {
                TextButton(onClick = { if (!controller.startNextTask()) notice = "暂时不能启动下一件事。" },
                    modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("启动下一件") }
            }
            if (busy || task !is TaskState.Idle) CloudTaskStatus(task, busy)
            if (liveId != null && liveId != state.residualTask?.taskId) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("云端任务 · " + userStatus(receipts.first { it.taskId == liveId }.status), color = Ink)
                    TextButton(onClick = {
                        if (!pending) {
                            val stop = app.cloud.stopTask(liveId)
                            notice = STOP_REQUEST_IN_PROGRESS
                            pending = true
                            scope.launch {
                                try { notice = stop.await().description() }
                                finally { pending = false }
                            }
                        }
                    }, enabled = !pending) { Text("停止") }
                }
            }
            // DEVICE_BUSY conflict: the cloud names a residual lock for this device while nothing
            // runs here. Cancellation releases the lock, not a grant to submit another task.
            state.residualTask?.takeIf { !planBusy && !busy }?.let { residual ->
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("本机有云端残留任务（${userStatus(residual.status)}）。操作结果待核实，结束任务不会自动重试。",
                        color = Ink, fontSize = 13.sp)
                    Text("任务 ID：${residual.taskId}", color = Muted, fontSize = 11.sp)
                    TextButton(onClick = {
                        if (!unlocking && !pending) {
                            unlocking = true; notice = null
                            scope.launch {
                                try {
                                    notice = stopResidualFromDashboard(
                                        residual, device, app.cloud::forceEndResidualTask, ::cloudError,
                                    )
                                } finally { unlocking = false }
                            }
                        }
                    }, enabled = !unlocking && !pending) {
                        Text(if (unlocking) "正在结束残留任务…" else "结束云端残留任务")
                    }
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (shown == null && (dialogue.isNotEmpty() || answering)) {
                    CanvasDialogue(dialogue, answering)
                } else if (shown == null) {
                    CanvasWelcome(enabled = !pending && liveId == null && !busy, chatOnly = selected.mode == InputMode.Talk, onWish = ::dispatch)
                } else {
                    CanvasConversation(shown, replay = false, onPause = { controller.pause(shown.taskId) },
                        onResume = { controller.resume(shown.taskId) }, onDetail = { replayId = shown.taskId },
                        priorDialogue = dialogue)
                }
            }
            if (!planBusy && !refreshing && !connected) {
                TextButton(onClick = { access = true }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                    Text("查看云端连接", color = Primary, fontSize = 13.sp)
                }
            }
            message?.let { Text(it, color = Muted, fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)) }
            if (devicePlanner) InputModePill(controller, dark = dark,
                modifier = Modifier.padding(horizontal = 16.dp).align(Alignment.Start))
            key(consentScope, editId) {
                CanvasComposer(
                    draft = draft, editing = editing, active = planBusy,
                    stoppable = plan != null && (plan.running || plan.held),
                    sending = pending, canSubmit = editing && length in 1..limit &&
                        (planBusy || devicePlanner || device == null || !executionReady || readyFor(draft.trim())),
                    onChange = { text ->
                        val marker = plan?.folderWindow
                        if (plan != null && plan.running && plan.groupedFolder && text.isNotBlank() &&
                            (marker == null || !controller.holdFolder(plan.taskId, marker))) controller.stop(plan.taskId)
                        app.cloud.inputCoordinator.updateDraft(text)
                        notice = null
                    },
                    onUnavailable = { notice = "设备端听写不可用，请检查麦克风权限或直接输入。" },
                    onStop = { keyboard?.hide(); plan?.let { controller.stop(it.taskId) } },
                    onSubmit = ::send,
                )
            }
        }
    }
}

private fun receiptSummary(summary: String?) = when (summary) {
    "OBSERVED_READ_VERIFIED" -> "当前页面的读取值已由手机重复核对。"
    "READ_VERIFIED" -> "手机已核对任务所需的页面证据。"
    "READ_NOT_VERIFIED" -> "未获得足够证据，不能确认任务完成。"
    "SENSITIVE_ACTION_DENIED" -> "手机已阻止受限操作。"
    "HUMAN_ACTION_REQUIRED" -> "任务已暂停，等待你核对。"
    else -> null
}

private fun guardLabel(category: String) = when (category) {
    "send_resume" -> "发送简历"
    "send_message" -> "对外发消息"
    "submit" -> "提交"
    "payment" -> "支付"
    "delete" -> "删除"
    else -> "受限操作"
}

private fun userStatus(status: String) = when (status) {
    "CONTROL_ONLY" -> "需更新，仅可查看或停止"
    "QUEUED" -> "等待设备领取"
    "RUNNING" -> "执行中"
    "STOPPING" -> "正在停止"
    "PAUSED_FOR_HUMAN" -> "等待你处理"
    "VERIFIED_DONE" -> "已验证完成"
    "PARTIAL_DONE" -> "部分完成"
    "CANCELLED" -> "云端已取消"
    "FALSE_DONE" -> "未通过结果核验"
    "OUT_OF_SCOPE" -> "超出授权范围"
    else -> "未完成"
}

internal fun whenText(ms: Long) = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(ms))

@Composable
private fun Panel(content: @Composable () -> Unit) = Surface(modifier = Modifier.fillMaxWidth(), shape = CardShape,
    color = canvasColors.surface, border = androidx.compose.foundation.BorderStroke(1.dp, Line), content = content)

@Composable
private fun Badge(icon: ImageVector, fg: Color, bg: Color) {
    Box(Modifier.size(42.dp).clip(RoundedCornerShape(13.dp)).background(bg), contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(23.dp), tint = fg)
    }
}

@Composable
private fun Heading(title: String, action: String? = null, onAction: () -> Unit = {}) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        if (action != null) TextButton(onClick = onAction) { Text(action, color = Primary, fontSize = 12.sp) }
    }
}

@Composable
private fun ActionRow(icon: ImageVector, title: String, subtitle: String, onClick: () -> Unit) {
    Panel {
        Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Badge(icon, Primary, Tint)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(title, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(subtitle, color = Muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Icon(MikaIcons.Chevron, null, tint = Muted, modifier = Modifier.size(18.dp))
        }
    }
}

internal fun planLabel(plan: PlanStatus) = when {
    plan.state == "STOPPING" -> "正在停止"
    plan.paused -> "已暂停"
    plan.held -> "请你接管"
    plan.running -> CloudDisplay.text(plan.stageLabel, "正在执行")
    else -> plan.outcomeLabel
}
