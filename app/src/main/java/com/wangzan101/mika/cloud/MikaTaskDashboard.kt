package com.wangzan101.mika.cloud

import android.app.Activity
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.wangzan101.mika.capsule.CapsuleMode
import com.wangzan101.mika.settings.FeatureFlags
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.settings.AndroidPermissionGuide
import com.wangzan101.mika.core.cloud.CloudApi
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

private val Page = Color(0xfff3f8fb)
private val Ink = Color(0xff17202a)
private val Muted = Color(0xff58677e)
private val Primary = Color(0xff285fe0)
private val Tint = Color(0xffebf0ff)
private val Line = Color(0xffdce4f0)
private val CardShape = RoundedCornerShape(13.dp)
// The cloud cancellation receipt has no device-fence acknowledgement.
private const val CLOUD_CANCEL_RECEIPT = "云端已确认取消，不能据此确认手机已停止。已交给系统的操作结果仍需核对，请勿重复执行。"
internal const val STOP_REQUEST_IN_PROGRESS = "已请求停止，正在核对云端状态。已交给系统的操作可能仍然生效。"
internal fun StopReceipt.description(): String = when (this) {
    StopReceipt.CLOUD_CANCELLED -> CLOUD_CANCEL_RECEIPT
    StopReceipt.REQUESTED -> "本机已收到停止请求，云端取消尚未确认。请核对回执和实际结果，勿重复执行。"
    StopReceipt.NO_MATCH -> "没有找到对应的运行任务，请刷新回执。"
}

private enum class Section(val label: String, val icon: ImageVector) {
    Home("首页", MikaIcons.Home), History("记录", MikaIcons.Clock), Me("我的", MikaIcons.Person)
}

@Composable
internal fun MikaTaskDashboard(app: MikaApp, onRun: (String) -> Unit) {
    val view = LocalView.current
    DisposableEffect(view) {
        // The dashboard is intentionally light even if the rest of the app uses a dark theme.
        val window = (view.context as? Activity)?.window
        val bars = window?.let { WindowCompat.getInsetsController(it, view) }
        val oldStatus = bars?.isAppearanceLightStatusBars
        val oldNavigation = bars?.isAppearanceLightNavigationBars
        bars?.isAppearanceLightStatusBars = true
        bars?.isAppearanceLightNavigationBars = true
        onDispose {
            if (oldStatus != null) bars.isAppearanceLightStatusBars = oldStatus
            if (oldNavigation != null) bars.isAppearanceLightNavigationBars = oldNavigation
        }
    }
    var section by rememberSaveable { mutableStateOf(Section.Home) }
    // Never parcel or persist a draft containing private text.
    val state by app.cloud.state.collectAsState()
    val consentScope = app.cloud.consentScope
    var draft by remember(consentScope) { mutableStateOf("") }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    var access by rememberSaveable { mutableStateOf(false) }
    var detail by rememberSaveable { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var notice by rememberSaveable { mutableStateOf<String?>(null) }
    val task by app.taskState.state.collectAsState()
    val busy by app.taskState.busy.collectAsState()
    val accessible by ScreenAccessibility.instance.collectAsState()
    val receipts by app.cloud.receipts.collectAsState()
    val scope = rememberCoroutineScope()
    val device = state.device
    val review by app.cloud.knowledgeReview.collectAsState()
    review?.let { key(it) { KnowledgeConsentPanel(app, it) } }
    // Requesting a review is not consent. Never remember this choice across tasks,
    // edits, screen recreation or account changes. A plain submit stays a single tap.
    var askPurposes by remember(device?.id, device?.knowledgeCapability, draft) { mutableStateOf(false) }
    val devicePlanner = app.cloud.devicePlanner
    val controller = app.cloud.plans
    LifecycleStartEffect(controller) {
        controller.reviewForeground = true
        onStopOrDispose {
            controller.reviewForeground = false
            controller.renewal.value?.close()
        }
    }
    val renewal by controller.renewal.collectAsState()
    renewal?.let { key(it) { V2RenewalPanel(it) } }
    val phase by controller.progress.collectAsState()
    val plan = phase?.takeIf { devicePlanner && it.scope == consentScope }
    val planBusy = plan?.let { it.running || it.held || it.state == "STOPPING" } == true
    val recentPlans by controller.history.collectAsState()
    val boundHistory = recentPlans.filter { it.scope == consentScope }
    val requested by app.capsule.requestedDetail.collectAsState()
    var replayId by remember(consentScope) { mutableStateOf<String?>(null) }
    LaunchedEffect(requested, consentScope, plan?.taskId, boundHistory) {
        val id = requested ?: return@LaunchedEffect
        if (plan?.taskId == id || boundHistory.any { it.taskId == id }) {
            access = false
            section = Section.History
            detail = null
            replayId = id
            app.capsule.openedDetail(id)
        }
    }
    val flags = remember(app) { FeatureFlags.get(app) }
    val islandMode by remember(flags) { flags.capsuleModeChanges() }.collectAsState(flags.capsuleMode())
    val summaries by remember(flags) { flags.islandSummaryChanges() }.collectAsState(flags.islandSummaries())
    val attachFailed by app.capsule.attachFailed.collectAsState()
    val islandEnabled = islandMode != CapsuleMode.Off
    val connected = !refreshing && state.accountReachable == true && device != null
    val islandState = when {
        !islandEnabled -> "已关闭"
        accessible == null -> "待授权"
        attachFailed -> "显示异常"
        else -> "已启用"
    }
    fun showIsland(enable: Boolean) {
        scope.launch(Dispatchers.IO) {
            flags.setCapsuleMode(if (enable) CapsuleMode.DuringTasks else CapsuleMode.Off)
        }
    }
    fun fixIsland() {
        if (!islandEnabled) showIsland(true)
        if (accessible == null || attachFailed) AndroidPermissionGuide.openAccessibilitySettings(app)
        else section = Section.Me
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
    val planReview by controller.review.collectAsState()
    planReview?.let { key(it) { V2ConsentPanel(it) } }
    val consentChange by app.cloud.consentBook.revision.collectAsState()
    var consentNotice by remember(consentScope, section) { mutableStateOf<String?>(null) }
    val consents by produceState<List<KnowledgeConsentBook.Row>?>(emptyList(), section, consentScope, consentChange) {
        value = if (section == Section.Me && consentScope != null) app.cloud.consentBook.readFor(consentScope)
            else emptyList()
    }
    LifecycleStartEffect(Unit) { revision++; onStopOrDispose { } }
    LaunchedEffect(revision, device?.id) {
        refreshing = true
        try {
            app.cloud.refresh()
        } finally { refreshing = false }
    }
    val liveId = receipts.firstOrNull { it.inProgress }?.taskId
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(section, revision, device?.id, liveId) {
        if (device == null) return@LaunchedEffect
        app.cloud.refreshReceipts()
        while (liveId != null) {
            delay(4_000)
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) app.cloud.refreshReceipts()
        }
    }
    val localRuns by produceState<List<RunSummary>>(emptyList(), section, revision, busy) {
        if (!devicePlanner && section == Section.History) value = withContext(Dispatchers.IO) { RunStore(app).list() }
    }
    fun readyFor(goal: String) = !state.stopStorageUnavailable && !state.stopIdentityUnavailable &&
        state.accountReachable == true && !refreshing && !pending && intentSubmissionReady(goal,
        accessible != null, busy || liveId != null || planBusy, state.ota.requiresUpgrade())
    val canSend = readyFor(draft)
    fun start(again: PlanStatus? = null) {
        val sent = again?.goal ?: draft
        if (again != null && (again.scope != app.cloud.consentScope || !devicePlanner ||
                again.unresolved || again.running || again.held || again.state == "STOPPING" || sent.isBlank())) return
        if (pending) return
        notice = null
        if (device == null) { access = true; return }
        if (!readyFor(sent)) return
        replayId = null
        section = Section.Home
        keyboard?.hide()
        val showReview = again == null && askPurposes
        askPurposes = false
        pending = true
        scope.launch {
            try {
                val result = if (devicePlanner) app.cloud.submitDevicePlan(sent, showReview)
                    else if (showReview) app.cloud.submitWithDataReview(sent)
                    else app.cloud.submitIntent(sent, dashboardEntry = true)
                if (result == null) {
                    if (again == null && draft == sent) draft = ""
                    notice = if (devicePlanner) null else "云端已受理。执行进度与最终结果见任务回执。"
                } else notice = cloudError(result)
            } finally { pending = false }
        }
    }
    BackHandler(enabled = !access && detail == null && section != Section.Home) { section = Section.Home }
    if (access) {
        CloudAccessSettings(onBack = { access = false; revision++ })
        return
    }
    val replay = replayId?.let { id ->
        plan?.takeIf { it.taskId == id } ?: boundHistory.firstOrNull { it.taskId == id }
    }
    if (replay != null) {
        AlertDialog(
            containerColor = Color.White, titleContentColor = Ink, textContentColor = Ink,
            onDismissRequest = { replayId = null },
            title = { Text("任务详情") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(CloudDisplay.text(replay.goal, "未保留原始愿望"), fontWeight = FontWeight.SemiBold)
                    Text(planLabel(replay) + " · " + replay.step + " 步" +
                        if (replay.startedAt > 0) " · " + whenText(replay.startedAt) else "", fontSize = 13.sp)
                    PlanTimeline(replay.timeline)
                    HorizontalDivider()
                    SelectionContainer { Text(CloudDisplay.text(replay.message, "没有可显示的结果。")) }
                    if (replay.unresolved) Text("操作结果尚待核实，不能直接重复执行。")
                    SelectionContainer { Text("任务 ID：" + replay.taskId, fontSize = 11.sp) }
                }
            },
            confirmButton = {
                if (!replay.running && !replay.held && replay.state != "STOPPING" && !replay.unresolved && replay.goal.isNotBlank()) {
                    TextButton(onClick = { start(replay) },
                        enabled = devicePlanner && device != null && readyFor(replay.goal)) { Text("再执行一次") }
                }
            },
            dismissButton = { TextButton(onClick = { replayId = null }) { Text("关闭") } },
        )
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
            } }, confirmButton = { TextButton(onClick = { detail = null }) { Text("关闭") } })
    }

    Column(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.White, Page, Color(0xffeef5f8)))).statusBarsPadding().imePadding()) {
        key(section) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(if (section == Section.Home) "Mika" else section.label, color = Ink, fontSize = 28.sp, fontWeight = FontWeight.ExtraBold)
                        Text(if (section == Section.Home) "AI 手机助手" else if (section == Section.History) "查看每一步和最终结果" else "设备与偏好", color = Muted, fontSize = 13.sp)
                    }
                }
            }
            if (section != Section.Home && plan != null && (plan.running || plan.held)) item {
                Panel {
                    Row(Modifier.padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(planLabel(plan) + " · 返回任务", color = Primary,
                            modifier = Modifier.weight(1f).clickable { section = Section.Home }.padding(vertical = 12.dp))
                        TextButton(onClick = { controller.stop(plan.taskId) }) { Text("停止", color = Color(0xffb83443)) }
                    }
                }
            }
            if (section == Section.Home) {
                item {
                    Panel {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            ReadyChip("无障碍", if (accessible == null) "去开启" else "已连接", accessible != null) {
                                AndroidPermissionGuide.openAccessibilitySettings(app)
                            }
                            ReadyChip("后台弹出", "去核对", null) { AndroidPermissionGuide.openAppDetails(app) }
                            ReadyChip("灵动岛", islandState, islandEnabled && accessible != null && !attachFailed, ::fixIsland)
                            ReadyChip("云端", when {
                                refreshing -> "检查中"
                                connected -> "已连接"
                                else -> "去连接"
                            }, connected) { access = true }
                        }
                    }
                }
                if (!planBusy) item {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("想让 Mika 帮你做什么？", color = Ink, fontWeight = FontWeight.Bold, fontSize = 19.sp)
                        Panel {
                            Column {
                                BasicTextField(draft, { draft = it; notice = null }, Modifier.fillMaxWidth()
                                    .padding(18.dp).heightIn(min = 134.dp).semantics { contentDescription = "任务要求" },
                                    textStyle = TextStyle(color = Ink, fontSize = 17.sp, lineHeight = 25.sp), cursorBrush = SolidColor(Primary),
                                    maxLines = 7, enabled = !pending, decorationBox = { inner ->
                                        Box { if (draft.isEmpty()) Text("说说你想达到的结果…", color = Muted, fontSize = 15.sp); inner() }
                                    })
                                HorizontalDivider(color = Line)
                                Row(Modifier.fillMaxWidth().background(Color(0xfff5f9fd)).padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Text("说出愿望就好", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(start = 7.dp))
                                    Spacer(Modifier.weight(1f))
                                    Button(onClick = { start() },
                                        enabled = if (device == null) draft.isNotBlank() && !pending else canSend,
                                        shape = CircleShape, colors = ButtonDefaults.buttonColors(containerColor = Primary)) {
                                        Icon(MikaIcons.Play, null, Modifier.size(15.dp)); Spacer(Modifier.width(5.dp))
                                        Text(if (pending) "正在提交…" else "开始执行", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                        }
                        if (Build.VERSION.SDK_INT >= 31 && device?.knowledgeCapability == true &&
                            state.accountReachable == true && !busy && !planBusy && liveId == null && draft.isNotBlank()) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(askPurposes, { askPurposes = it }, enabled = canSend)
                                Text("执行前查看本次数据用途（可选，默认不授权）", color = Muted, fontSize = 12.sp)
                            }
                        }
                        if (draft.codePointCount(0, draft.length) > CloudApi.MAX_INTENT) Text("要求超过 ${CloudApi.MAX_INTENT} 字，请精简后再提交。", color = Color(0xffa83243), fontSize = 12.sp)
                        val message = if (state.stopStorageUnavailable) cloudError("E_STORAGE_UNAVAILABLE")
                            else if (state.stopIdentityUnavailable) cloudError("E_STOP_IDENTITY_UNAVAILABLE")
                            else notice ?: when {
                            liveId != null && liveId == state.fencedTaskId -> cloudError("TASK_FENCED")
                            busy || liveId != null -> "设备有任务在运行或等待处理。"
                            device != null && accessible == null -> "需先开启无障碍服务。"
                            state.error != null -> cloudError(state.error!!)
                            else -> null
                        }
                        message?.let { Text(it, color = Muted, fontSize = 13.sp) }
                    }
                }
                if (plan != null) item {
                    PlanCard(plan,
                        onPause = { controller.pause(plan.taskId) },
                        onStop = { controller.stop(plan.taskId) },
                        onContinue = { controller.resume(plan.taskId) },
                        onAmend = { controller.amend(plan.taskId, it) },
                        onDetail = { replayId = plan.taskId })
                }
                if (busy || task !is TaskState.Idle) item { CloudTaskStatus(task, busy) }
                if (liveId != null) item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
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
            }
            if (section != Section.Me) {
                item { Heading(if (section == Section.Home) "最近任务" else "任务时间轴",
                    if (section == Section.Home) "全部记录" else "刷新") { if (section == Section.Home) section = Section.History else revision++ } }
                val entries = if (section == Section.Home) receipts.take(3) else receipts
                val native = if (section == Section.Home) boundHistory.take(3) else boundHistory
                if (entries.isEmpty() && native.isEmpty()) item { Panel { Text("还没有任务记录。", Modifier.padding(16.dp), color = Muted, fontSize = 14.sp) } }
                items(native, key = { "native:" + it.taskId }) { r ->
                    ActionRow(MikaIcons.Clock, CloudDisplay.text(r.goal, "本机任务"),
                        planLabel(r) + " · " + r.step + " 步" + if (r.startedAt > 0) " · " + whenText(r.startedAt) else ""
                    ) { replayId = r.taskId }
                }
                items(entries, key = { "receipt:" + it.taskId }) { r ->
                    ActionRow(MikaIcons.Clock, "任务 · ${userStatus(r.status)}", whenText(r.receivedAtMs) + if (r.refreshUnavailable) " · 状态待刷新" else "") { detail = r.taskId }
                }
                if (section == Section.History && localRuns.isNotEmpty()) {
                    item { Heading("本机运行记录") }
                    items(localRuns, key = { "local:" + it.id }) { r ->
                        ActionRow(MikaIcons.Doc, CloudDisplay.text(r.goal, "本机任务"), CloudDisplay.text(r.judged ?: r.outcome ?: "无终态", "查看运行记录") + " · " + whenText(r.startedAtMs)) { onRun(r.id) }
                    }
                }
            } else {
                item { Heading("权限自检") }
                item {
                    ActionRow(MikaIcons.Phone, "无障碍服务",
                        if (accessible != null) "已连接 · 可供灵动岛显示" else "未开启 · 前往系统设置"
                    ) { AndroidPermissionGuide.openAccessibilitySettings(app) }
                }
                item {
                    ActionRow(MikaIcons.Gear, "后台弹出界面",
                        "仅系统可核准，点此前往应用信息核对"
                    ) { AndroidPermissionGuide.openAppDetails(app) }
                }
                item {
                    ActionRow(MikaIcons.Phone, Build.MODEL.ifBlank { "Android" } + " · 云端连接",
                        if (connected) "已连接 · 查看版本和更新" else "连接状态待核对 · 点此查看"
                    ) { access = true }
                }
                item {
                    ActionRow(MikaIcons.Gear, "任务通知", "查看系统通知权限与任务状态") {
                        AndroidPermissionGuide.openNotifications(app)
                    }
                    ActionRow(MikaIcons.Gear, "后台电池管理", "长任务可在系统中核对后台运行设置") {
                        AndroidPermissionGuide.openBatteryOptimization(app)
                    }
                    ActionRow(MikaIcons.Gear, "系统悬浮窗", "仅在系统要求时核对；灵动岛优先使用无障碍覆盖层") {
                        AndroidPermissionGuide.openOverlayPermission(app)
                    }
                }
                item { Heading("灵动岛") }
                item {
                    Panel {
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) {
                            Option("任务期间显示", if (attachFailed) "显示异常，请检查无障碍服务" else "离开 Mika 时显示，空闲时隐藏",
                                islandEnabled) { enabled ->
                                showIsland(enabled)
                                if (enabled && accessible == null) AndroidPermissionGuide.openAccessibilitySettings(app)
                            }
                            HorizontalDivider(color = Line)
                            Option("实时摘要", "关闭后仅在展开时显示进度详情", summaries, flags::setIslandSummaries)
                            if (attachFailed) TextButton(onClick = ::fixIsland) { Text("检查显示权限") }
                        }
                    }
                }
                item { Heading("隐私与安全") }
                item {
                    Panel {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("账号与验证码", color = Ink, fontWeight = FontWeight.SemiBold)
                            Text("遇到密码、验证码或身份验证，请你亲自处理，不要把这些内容写进愿望。", color = Muted, fontSize = 13.sp)
                            Text("支付与资金", color = Ink, fontWeight = FontWeight.SemiBold)
                            Text("支付、转账和资产操作不会交给 Mika 执行。请停止任务后自行处理。", color = Muted, fontSize = 13.sp)
                        }
                    }
                }
                if (consentScope != null) {
                    if (Build.VERSION.SDK_INT >= 31 && app.packageName == "com.wangzan101.mika.dev" &&
                        (app.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
                        item {
                            var registering by remember { mutableStateOf(false) }
                            ActionRow(MikaIcons.Doc, "登记学习验证密钥", "需独立登记单和强生物识别。不会启用学习或授权任何任务。") {
                                val activity = view.context as? Activity
                                if (activity != null && !registering && !pending && !busy && !planBusy) {
                                    registering = true
                                    scope.launch {
                                        try {
                                            consentNotice = KnowledgeEnrollment.prepare(activity, app, consentScope)
                                        } finally { registering = false }
                                    }
                                }
                            }
                        }
                    }
                    item {
                        ActionRow(MikaIcons.Doc, "导出诊断日志", "仅导出设备状态、时间、步数和结果类别，不含任务正文") {
                            exportOwner = consentScope
                            export.launch("Mika-diagnostics.txt")
                        }
                    }
                    exportNotice?.let { item { Text(it, color = Muted, fontSize = 13.sp) } }
                    val decisions = consents.orEmpty().filter {
                        it.scope == consentScope && it.state != KnowledgeConsentBook.State.REVOKED
                    }.groupBy { it.task }
                    if (consents == null) item { Text("无法读取本机数据用途回执。请勿据此认定已撤销。") }
                    if (decisions.isNotEmpty()) item { Heading("任务数据用途") }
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
            }
        }
        }
        Surface(color = Color.White, tonalElevation = 1.dp, shadowElevation = 3.dp) {
            Row(Modifier.fillMaxWidth().navigationBarsPadding().heightIn(min = 65.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                for (s in Section.entries) {
                    val color = if (s == section) Primary else Muted
                    TextButton(onClick = { keyboard?.hide(); section = s }, modifier = Modifier.weight(1f)) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(s.icon, null, Modifier.size(20.dp), tint = color)
                            Text(s.label, color = color, fontSize = 12.sp)
                        }
                    }
                }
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

private fun whenText(ms: Long) = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(ms))

@Composable
private fun Panel(content: @Composable () -> Unit) = Surface(modifier = Modifier.fillMaxWidth(), shape = CardShape,
    color = Color.White, border = androidx.compose.foundation.BorderStroke(1.dp, Line), content = content)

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

@Composable
private fun RowScope.ReadyChip(name: String, value: String, ready: Boolean?, click: () -> Unit) {
    Column(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).clickable(onClick = click)
        .padding(vertical = 5.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(name, color = Ink, fontWeight = FontWeight.Medium, fontSize = 13.sp, maxLines = 1)
        Text(value, fontSize = 12.sp, maxLines = 1, color = when (ready) {
            true -> Color(0xff177957)
            false -> Color(0xffb3481a)
            null -> Primary
        })
    }
}

@Composable
private fun Option(title: String, hint: String, value: Boolean, changed: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, color = Ink, fontWeight = FontWeight.Medium, fontSize = 15.sp)
            Text(hint, color = Muted, fontSize = 12.sp)
        }
        Switch(value, changed, modifier = Modifier.semantics { contentDescription = title },
            colors = SwitchDefaults.colors(checkedTrackColor = Primary))
    }
}

private fun planLabel(plan: PlanStatus) = when {
    plan.state == "STOPPING" -> "正在停止"
    plan.paused -> "已暂停"
    plan.held -> "请你接管"
    plan.running -> CloudDisplay.text(plan.stageLabel, "正在执行")
    plan.state == "VERIFIED_DONE" -> "已完成"
    plan.state == "CANCELLED" -> "已停止"
    plan.unresolved -> "结果待核实"
    else -> "未完成"
}

@Composable
private fun PlanCard(
    plan: PlanStatus, onPause: () -> Unit, onStop: () -> Unit,
    onContinue: () -> Unit, onAmend: (String) -> Boolean, onDetail: () -> Unit,
) {
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    var edit by remember(plan.taskId) { mutableStateOf(false) }
    var amendment by remember(plan.taskId) { mutableStateOf("") }
    var rejected by remember(plan.taskId) { mutableStateOf(false) }
    Panel {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            val active = plan.held || plan.running
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(planLabel(plan) + (if (plan.step > 0) " · 第 " + plan.step + " 步" else ""),
                    Modifier.weight(1f), color = if (plan.held) Color(0xffa0451d) else Ink,
                    fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                if (active) {
                    Button(onClick = { keyboard?.hide(); onStop() },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xffb83443))) { Text("停止") }
                } else TextButton(onClick = onDetail) { Text("查看详情") }
            }
            if (active && plan.goal.isNotBlank()) {
                Text(CloudDisplay.text(plan.goal, "当前任务"), color = Ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            SelectionContainer {
                val info = if (plan.running) plan.thoughtSummary.ifBlank { plan.message } else plan.message
                Text(CloudDisplay.text(info, "请查看当前任务进度。"), color = if (active) Primary else Ink)
            }
            if (plan.unresolved) {
                Text("这次操作的结果待核实，不会自动重放。", color = Muted, fontSize = 13.sp)
            }
            if (plan.running || plan.canResume) {
                if (plan.held || edit) {
                    Text("继续或补充会保留进度，已执行的操作不会撤销。", fontSize = 12.sp, color = Muted)
                }
                if (edit) {
                    OutlinedTextField(amendment, { amendment = it; rejected = false },
                        modifier = Modifier.fillMaxWidth(), label = { Text("补充指令") }, maxLines = 4)
                    if (rejected) Text("未能提交，请核对内容与任务状态。", color = Color(0xffa83243))
                    Row {
                        TextButton(onClick = { keyboard?.hide(); edit = false; amendment = "" }) { Text("取消") }
                        Button(onClick = {
                            keyboard?.hide()
                            rejected = !onAmend(amendment.trim())
                            if (!rejected) { edit = false; amendment = "" }
                        }, enabled = CloudApi.validIntent(amendment.trim())) { Text("提交补充") }
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (plan.running) OutlinedButton(onClick = onPause) { Text("暂停 / 我来接管") }
                        else OutlinedButton(onClick = onContinue) { Text("继续") }
                        TextButton(onClick = {
                            if (plan.running) onPause()
                            edit = true
                        }) { Text("补充一句") }
                    }
                }
            }
            if (plan.timeline.isNotEmpty()) {
                HorizontalDivider(color = Line)
                PlanTimeline(plan.timeline.takeLast(5).asReversed())
                if (plan.timeline.size > 5) TextButton(onClick = onDetail) { Text("查看全部步骤") }
            }
        }
    }
}

@Composable
private fun PlanTimeline(steps: List<PlanTimelineStep>) {
    for (step in steps) {
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Box(Modifier.size(26.dp).clip(CircleShape).background(Tint), contentAlignment = Alignment.Center) {
                Text(step.step.toString(), color = Primary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            Column(Modifier.weight(1f).padding(start = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(CloudDisplay.text(step.stageLabel, "任务进度"), fontWeight = FontWeight.SemiBold,
                    color = Ink, fontSize = 14.sp)
                val summary = CloudDisplay.text(step.thoughtSummary, "")
                if (summary.isNotEmpty()) Text(summary, color = Muted, fontSize = 13.sp, lineHeight = 19.sp)
                val action = listOf(step.action, step.result).map { CloudDisplay.text(it, "") }
                    .filter { it.isNotBlank() && it != summary }.distinct().joinToString(" · ")
                if (action.isNotBlank()) Text(action, color = Primary, fontSize = 12.sp)
            }
        }
    }
}
