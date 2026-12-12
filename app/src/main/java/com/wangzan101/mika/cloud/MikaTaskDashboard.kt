package com.wangzan101.mika.cloud

import android.app.Activity
import android.os.Build
import androidx.activity.compose.BackHandler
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
import com.wangzan101.mika.chat.ui.ChatCopy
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
    Home("首页", MikaIcons.Home), History("历史", MikaIcons.Clock), Me("我的", MikaIcons.Person)
}

@Composable
internal fun MikaTaskDashboard(app: MikaApp, onSettings: () -> Unit, onMore: () -> Unit, onRun: (String) -> Unit) {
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
    var draft by remember { mutableStateOf("") }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    var access by rememberSaveable { mutableStateOf(false) }
    var detail by rememberSaveable { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var notice by rememberSaveable { mutableStateOf<String?>(null) }
    val state by app.cloud.state.collectAsState()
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
    val consentScope = app.cloud.consentScope
    val devicePlanner = app.cloud.devicePlanner
    val controller = app.cloud.plans
    val phase by controller.progress.collectAsState()
    val plan = phase?.takeIf { devicePlanner && it.scope == consentScope }
    val planBusy = plan?.let { it.running || it.held } == true
    val recentPlans by controller.history.collectAsState()
    val planChoices by controller.choice.collectAsState()
    val planReview by controller.review.collectAsState()
    planReview?.let { key(it) { V2ConsentPanel(it) } }
    planChoices?.let { choice ->
        key(choice.id) {
            var find by remember { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = { controller.stop(choice.id) },
                title = { Text("这次要用哪个应用？") },
                text = {
                    Column {
                        Text("仅本次使用你选的应用，不会上传其他应用的列表。", fontSize = 13.sp)
                        OutlinedTextField(find, { find = it }, singleLine = true, label = { Text("按应用名筛选") })
                        LazyColumn(Modifier.heightIn(max = 320.dp)) {
                            items(choice.options.filter { it.second.contains(find, true) }, key = { it.first }) { target ->
                                Column(Modifier.fillMaxWidth().clickable { choice.choose(target) }.padding(10.dp)) {
                                    Text(target.second, color = Ink)
                                    Text(target.first, fontSize = 11.sp, color = Muted)
                                }
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { controller.stop(choice.id) }) { Text("取消任务") } },
            )
        }
    }
    val consentChange by app.cloud.consentBook.revision.collectAsState()
    var consentNotice by remember(consentScope, section) { mutableStateOf<String?>(null) }
    val consents by produceState<List<KnowledgeConsentBook.Row>?>(emptyList(), section, consentScope, consentChange) {
        value = if (section == Section.Me && consentScope != null) app.cloud.consentBook.readFor(consentScope)
            else emptyList()
    }
    val suggestions by app.recommendedTasks.tasks.collectAsState()
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { app.recommendedTasks.ensureLoaded(
            retired = { ChatCopy.retiredRecommendationSeeds(app) }, seed = { ChatCopy.recommendationSeeds() }) }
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
        if (section == Section.History) value = withContext(Dispatchers.IO) { RunStore(app).list() }
    }
    val canSend = !state.stopStorageUnavailable && !state.stopIdentityUnavailable &&
        state.accountReachable == true && !refreshing && !pending && intentSubmissionReady(draft,
        device?.remaining ?: 0, accessible != null, busy || liveId != null || planBusy || plan?.unresolved == true, state.ota.requiresUpgrade())
    fun start() {
        if (pending) return
        notice = null
        if (device == null) { access = true; return }
        if (!canSend) return
        val sent = draft
        keyboard?.hide()
        val showReview = askPurposes
        askPurposes = false
        pending = true
        scope.launch {
            try {
                val result = if (devicePlanner) app.cloud.submitDevicePlan(sent, showReview)
                    else if (showReview) app.cloud.submitWithDataReview(sent)
                    else app.cloud.submitIntent(sent, dashboardEntry = true)
                if (result == null) {
                    if (draft == sent) draft = ""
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
                        Text(if (section == Section.Home) "AI 手机助手 · 暂时免费" else if (section == Section.History) "任务与运行回执" else "设备与偏好", color = Muted, fontSize = 13.sp)
                    }
                    Surface(onClick = { access = true }, shape = CircleShape, color = Color(0xfff5f9fd),
                        border = androidx.compose.foundation.BorderStroke(1.dp, Line)) {
                        Row(Modifier.padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(MikaIcons.Chart, null, Modifier.size(19.dp), tint = Primary)
                            Spacer(Modifier.width(7.dp))
                            Column {
                                Text(device?.let { (if (state.accountReachable == true) "今日免费额度：" else "上次额度：") + "${it.remaining} / ${it.quota}" } ?: "云端接入",
                                    color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                                if (device != null && device.quota > 0) {
                                    Spacer(Modifier.height(3.dp))
                                    Box(Modifier.width(94.dp).height(3.dp).clip(CircleShape).background(Line)) {
                                        Box(Modifier.fillMaxHeight().fillMaxWidth((device.remaining.toFloat() / device.quota).coerceIn(0f, 1f))
                                            .background(Brush.horizontalGradient(listOf(Primary, Color(0xff43bfc9)))))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (section == Section.Home) {
                item {
                    Panel {
                        Row(Modifier.fillMaxWidth().clickable { access = true }.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("本机设备：" + Build.MODEL.ifBlank { "Android" }, color = Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                                val connected = !refreshing && state.accountReachable == true && device != null
                                Text(when {
                                    refreshing -> "正在核验云端连接"
                                    device == null -> "设备待授权"
                                    !connected -> "设备已授权 · 连接待核验"
                                    else -> "● 云端已连接 · " + if (accessible != null) "无障碍已就绪" else "无障碍未就绪"
                                }, color = if (connected) Color(0xff16704f) else Muted, fontSize = 12.sp)
                            }
                            Text("连接状态", color = Muted, fontSize = 12.sp)
                            Icon(MikaIcons.Chevron, null, Modifier.size(17.dp), tint = Muted)
                        }
                    }
                }
                item {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("你想让 Mika 帮你操作什么？", color = Ink, fontWeight = FontWeight.Bold, fontSize = 19.sp)
                        Panel {
                            Column {
                                BasicTextField(draft, { draft = it; notice = null }, Modifier.fillMaxWidth()
                                    .padding(14.dp).heightIn(min = 74.dp).semantics { contentDescription = "任务要求" },
                                    textStyle = TextStyle(color = Ink, fontSize = 16.sp), cursorBrush = SolidColor(Primary),
                                    maxLines = 5, enabled = !pending, decorationBox = { inner ->
                                        Box { if (draft.isEmpty()) Text("说明要用的应用、要做的事和预期结果…", color = Muted, fontSize = 15.sp); inner() }
                                    })
                                HorizontalDivider(color = Line)
                                Row(Modifier.fillMaxWidth().background(Color(0xfff5f9fd)).padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Text("自然语言输入", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(start = 7.dp))
                                    Spacer(Modifier.weight(1f))
                                    Button(onClick = ::start,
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
                            device != null && device.remaining <= 0 -> "今日额度不足，请在云端接入中查看。"
                            device != null && accessible == null -> "需先开启无障碍服务。"
                            state.error != null -> cloudError(state.error!!)
                            else -> null
                        }
                        message?.let { Text(it, color = Muted, fontSize = 13.sp) }
                    }
                }
                if (plan != null) item {
                    Panel {
                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(when {
                                plan.running -> if (plan.step > 0) "执行中 · 第 " + plan.step + " 步" else "准备执行"
                                plan.held -> "已暂停 · 请接管"
                                plan.state == "VERIFIED_DONE" -> "已完成"
                                plan.state == "CANCELLED" -> "已停止"
                                else -> "未确认完成"
                            }, color = Ink, fontWeight = FontWeight.SemiBold)
                            SelectionContainer { Text(plan.message, color = Ink) }
                            if (planBusy) {
                                Row {
                                    Button(onClick = { controller.stop(plan.taskId) }) { Text("停止") }
                                    TextButton(onClick = {
                                        controller.stop(plan.taskId)
                                        notice = "已停止旧要求。请填写新目标后重新开始，旧步骤不会重放。"
                                    }) { Text("停止并修改要求") }
                                }
                            } else if (plan.unresolved) {
                                Text("上次操作结果不明。请先查看目标应用的实际结果，不要重复提交。", color = Muted)
                                TextButton(onClick = { scope.launch { controller.acknowledge(plan.taskId, plan.scope) } }) {
                                    Text("已人工核对，不重放")
                                }
                            }
                        }
                    }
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
                if (suggestions.isNotEmpty()) item { Heading("常用指令") }
                items(suggestions.take(6).chunked(3)) { group ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        for (example in group) Surface(onClick = { draft = example.prompt; notice = null }, modifier = Modifier.weight(1f),
                            border = androidx.compose.foundation.BorderStroke(1.dp, Line), color = Color.White, shape = RoundedCornerShape(16.dp)) {
                            Column(Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Icon(MikaIcons.Doc, null, Modifier.size(20.dp), tint = Primary)
                                Text(example.title, color = Ink, maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold)
                                Text("填入要求", fontSize = 11.sp, color = Muted)
                            }
                        }
                        repeat(3 - group.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
            if (section != Section.Me) {
                item { Heading(if (section == Section.Home) "最近任务" else "云端回执",
                    if (section == Section.Home) "全部历史" else "刷新") { if (section == Section.Home) section = Section.History else revision++ } }
                val entries = if (section == Section.Home) receipts.take(3) else receipts
                val native = recentPlans.filter { it.scope == consentScope }.take(if (section == Section.Home) 3 else 20)
                if (entries.isEmpty() && native.isEmpty()) item { Panel { Text("暂无本机收到的云端回执。", Modifier.padding(16.dp), color = Muted, fontSize = 14.sp) } }
                items(native, key = { "native:" + it.taskId }) { r ->
                    Panel {
                        Column(Modifier.padding(12.dp)) {
                            Text(userStatus(r.state) + " · " + r.step + " 步", color = Ink)
                            Text(r.message, fontSize = 13.sp, color = Muted)
                            SelectionContainer { Text("任务 ID：" + r.taskId, fontSize = 11.sp, color = Muted) }
                        }
                    }
                }
                items(entries, key = { "receipt:" + it.taskId }) { r ->
                    ActionRow(MikaIcons.Clock, "任务 · ${userStatus(r.status)}", whenText(r.receivedAtMs) + if (r.refreshUnavailable) " · 状态待刷新" else "") { detail = r.taskId }
                }
                if (section == Section.Home) item {
                    Surface(shape = RoundedCornerShape(10.dp), color = Tint, modifier = Modifier.fillMaxWidth()) {
                        Text("提示：写下你想做的事，点「开始执行」。需要你确认时，Mika 会暂停。",
                            Modifier.padding(horizontal = 12.dp, vertical = 9.dp), color = Muted, fontSize = 12.sp)
                    }
                }
                if (section == Section.History && localRuns.isNotEmpty()) {
                    item { Heading("本机运行记录") }
                    items(localRuns, key = { "local:" + it.id }) { r ->
                        ActionRow(MikaIcons.Doc, CloudDisplay.text(r.goal, "本机任务"), CloudDisplay.text(r.judged ?: r.outcome ?: "无终态", "查看运行记录") + " · " + whenText(r.startedAtMs)) { onRun(r.id) }
                    }
                }
            } else {
                item { Heading("设备与账户") }
                if (devicePlanner && (device?.knowledgeCapability != true || Build.VERSION.SDK_INT < 31)) {
                    item { Text("本机暂未开通经验归纳，不影响直接执行。", color = Muted, fontSize = 13.sp) }
                }
                item { ActionRow(MikaIcons.Phone, "云端接入", "授权、任务额度、权限、进度与更新") { access = true } }
                if (consentScope != null) {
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
                item { ActionRow(MikaIcons.Gear, "Mika 设置", "现有设置与偏好") { onSettings() } }
                item { ActionRow(MikaIcons.Apps, "更多功能", "会话、计划、记忆与工具") { onMore() } }
            }
        }
        }
        Surface(color = Color.White, tonalElevation = 1.dp, shadowElevation = 3.dp) {
            Row(Modifier.fillMaxWidth().navigationBarsPadding().heightIn(min = 65.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                for (s in Section.entries) {
                    val color = if (s == section) Primary else Muted
                    TextButton(onClick = { section = s }, modifier = Modifier.weight(1f)) {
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
