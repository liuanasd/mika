package com.wangzan101.mika.cloud

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.snap
import com.wangzan101.mika.ui.components.ambientPhase
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wangzan101.mika.core.cloud.CloudConversationTurn
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaTheme
import kotlinx.coroutines.delay

private val Ink @Composable get() = canvasColors.ink
private val Grey @Composable get() = canvasColors.muted
private val Link @Composable get() = canvasColors.link
private val Mist @Composable get() = canvasColors.mist
private val Glow = Color(0xff2470ff)
private val Card = RoundedCornerShape(19.dp)
private const val PHASE_LIMIT = 12

@Composable
internal fun MikaCanvasReplay(
    plan: PlanStatus, again: Boolean, resume: Boolean,
    onBack: () -> Unit, onRepeat: () -> Unit, onResume: () -> Unit,
    onContinueSession: (() -> Unit)? = null,
) {
    Column(Modifier.fillMaxSize().background(canvasColors.surface).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(MikaIcons.Back, "返回", tint = Ink) }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(plan.canvasTitle(), color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
                    overflow = TextOverflow.Ellipsis, maxLines = 1)
                ReplayClock(plan)
            }
            Spacer(Modifier.width(48.dp))
        }
        Box(Modifier.weight(1f).fillMaxWidth()) { CanvasConversation(plan, replay = true) }
        if (plan.running) {
            Button(onClick = onBack, modifier = Modifier.fillMaxWidth().padding(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Link)) { Text("返回正在执行的任务") }
        } else {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (onContinueSession != null) {
                    Button(
                        onClick = onContinueSession,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Glow, contentColor = Color.White),
                        shape = RoundedCornerShape(16.dp),
                    ) { Text("继续此会话（追问或下发新任务）") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = onRepeat, enabled = again, modifier = Modifier.weight(1f).heightIn(min = 50.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Mist, contentColor = Ink,
                            disabledContainerColor = Mist, disabledContentColor = Grey),
                        shape = RoundedCornerShape(16.dp), contentPadding = PaddingValues(10.dp)) { Text("再跑一次") }
                    Button(onClick = onResume, enabled = resume, modifier = Modifier.weight(1.2f).heightIn(min = 50.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (onContinueSession != null) Mist else Glow,
                            contentColor = if (onContinueSession != null) Ink else Color.White,
                            disabledContainerColor = Mist, disabledContentColor = Grey,
                        ),
                        shape = RoundedCornerShape(16.dp), contentPadding = PaddingValues(10.dp)) { Text("从检查点继续") }
                }
            }
        }
    }
}

@Composable
internal fun CanvasDialogue(turns: List<CloudConversationTurn>, waiting: Boolean) {
    val list = rememberLazyListState()
    LaunchedEffect(turns.size, waiting) {
        val bottom = turns.lastIndex + if (waiting) 1 else 0
        if (bottom >= 0) list.scrollToItem(bottom)
    }
    LazyColumn(Modifier.fillMaxSize(), state = list,
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(15.dp)) {
        turns.forEachIndexed { i, turn -> item(key = i) { DialogueBubble(turn) } }
        if (waiting) item { Text("正在准备答复…", color = Grey, fontSize = 13.sp) }
    }
}

@Composable
private fun DialogueBubble(turn: CloudConversationTurn) {
    val user = turn.role == "user"
    val text = CloudDisplay.text(turn.text, "")
    if (text.isEmpty()) return
    Box(Modifier.fillMaxWidth(), contentAlignment = if (user) Alignment.CenterEnd else Alignment.CenterStart) {
        SelectionContainer {
            Text(text, color = Ink, fontSize = 16.sp, lineHeight = 24.sp,
                modifier = if (user) Modifier.widthIn(max = 560.dp)
                    .background(canvasColors.bubble, RoundedCornerShape(21.dp, 21.dp, 6.dp, 21.dp))
                    .padding(horizontal = 16.dp, vertical = 11.dp) else Modifier.padding(end = 12.dp))
        }
    }
}
@Composable
private fun ReplayClock(plan: PlanStatus) {
    val live = plan.running || plan.held || plan.state == "STOPPING"
    val now by produceState(System.currentTimeMillis(), plan.taskId, live) {
        while (live) {
            value = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val elapsed = plan.elapsedLabel(now)?.let { "已运行 $it" }
        ?: if (plan.startedAt > 0L) "开始于 " + whenText(plan.startedAt) else null
    val status = if (plan.canResume) "进度已保留" else planLabel(plan)
    Text(listOfNotNull(elapsed, "${plan.step} 步", status).joinToString(" · "),
        color = Grey, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 4.dp))
}

@Composable
internal fun CanvasConversation(
    plan: PlanStatus, replay: Boolean, onPause: () -> Unit = {}, onResume: () -> Unit = {},
    onDetail: () -> Unit = {}, priorDialogue: List<CloudConversationTurn> = emptyList(),
) = key(plan.taskId, replay) {
    val turns = remember(plan.goal, plan.turnBoundaries, plan.timeline) { plan.canvasTurns() }
    val list = rememberLazyListState()
    val terminal = !plan.running && !plan.held && plan.state != "STOPPING"
    var showAll by remember(plan.taskId, terminal) { mutableStateOf(false) }
    // v4.4 C06-1: the shared projection owns folding state, so canvas and capsule
    // converge and a terminal task folds both entries at once.
    val liveProgress = plan.liveProgressUiState(showAll)
    val compact = terminal && !replay && !showAll
    // A reader who scrolled back to an earlier stage keeps their position.
    var follow by remember { mutableStateOf(!replay) }
    if (!replay) {
        LaunchedEffect(list) {
            snapshotFlow { list.isScrollInProgress to list.canScrollForward }.collect { (moving, hasNext) ->
                if (moving) follow = !hasNext
            }
        }
        LaunchedEffect(plan.step, plan.state, turns.size) {
            if (follow) {
                withFrameNanos { }
                val end = list.layoutInfo.totalItemsCount - 1
                if (end >= 0 && follow && !list.isScrollInProgress) list.scrollToItem(end)
            }
        }
    }
    LazyColumn(Modifier.fillMaxSize(), state = list,
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(15.dp)) {
        if (!replay) priorDialogue.forEachIndexed { index, turn ->
            item(key = "dialogue:$index") { DialogueBubble(turn) }
        }
        turns.forEachIndexed { index, turn ->
            item(key = "wish:$index") {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                    if (index > 0) {
                        val label = if (index < plan.goalRevision) "中途转向 · v${index + 1}" else "补充要求"
                        Text(label, color = Grey, fontSize = 12.sp, modifier = Modifier.padding(bottom = 4.dp))
                    }
                    Box(Modifier.fillMaxWidth(.9f), contentAlignment = Alignment.CenterEnd) {
                        Text(turn.wish, fontSize = 16.sp, lineHeight = 24.sp, color = Ink,
                            modifier = Modifier.background(canvasColors.bubble, RoundedCornerShape(21.dp, 21.dp, 6.dp, 21.dp))
                                .padding(horizontal = 16.dp, vertical = 11.dp))
                    }
                }
            }
            // Break long runs into bounded, individually lazy sections. Never render thousands of rows at once.
            val activeTurn = index == turns.lastIndex && plan.running
            val activeNode = activeTurn && turn.steps.lastOrNull()?.result?.isEmpty() == true
            val settled = if (activeNode) turn.steps.dropLast(1) else turn.steps
            val blocks = maxOf(if (activeTurn) 1 else 0, (settled.size + PHASE_LIMIT - 1) / PHASE_LIMIT)
            if (!compact) for (block in 0 until blocks) {
                val from = block * PHASE_LIMIT
                val until = minOf(from + PHASE_LIMIT, settled.size)
                item(key = "steps:$index:$block") {
                    val last = block == blocks - 1
                    val live = activeTurn && last
                    TimelineSection(settled.subList(from, until), liveProgress, replay,
                        current = if (live) plan else null)
                }
            }
        }
        if (!replay && terminal && plan.timeline.isNotEmpty()) item(key = "disclosure") {
            val done = plan.verifiedOutcome
            Row(Modifier.fillMaxWidth().clip(Card).background(Mist)
                .semantics { stateDescription = if (showAll) "已展开" else "已收起" }
                .clickable(role = Role.Button) { showAll = !showAll }
                .padding(horizontal = 14.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(if (done) MikaIcons.Check else MikaIcons.ListChecks, null, tint = Link,
                    modifier = Modifier.size(18.dp))
                val elapsed = plan.elapsedLabel(System.currentTimeMillis())?.let { " · 耗时 $it" }.orEmpty()
                val label = if (done) "已完成 ${plan.timeline.size} 步" else "执行记录 · ${plan.timeline.size} 步"
                Text(label + plan.timeline.webCaption() + elapsed, fontSize = 14.sp, color = Ink,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f))
                Icon(MikaIcons.Chevron, if (showAll) "收起" else "展开", tint = Grey,
                    modifier = Modifier.size(16.dp).graphicsLayer { rotationZ = if (showAll) 90f else 0f })
            }
        }
        item(key = "outcome") {
            if (!plan.running) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (!plan.verifiedOutcome) {
                        Text(if (plan.unresolved) "结果待核实" else planLabel(plan),
                            fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
                            color = if (plan.held || plan.unresolved) canvasColors.amber else Grey)
                    }
                    SelectionContainer {
                        Text(CloudDisplay.text(plan.message, "暂无可显示的结果。"), color = Ink, fontSize = 16.sp, lineHeight = 25.sp)
                    }
                    if (plan.unresolved) Text("请先核对实际结果，当前操作不会自动重放。", color = Grey, fontSize = 13.sp)
                    if (plan.held && plan.canResume) {
                        Text("已暂停，可保留进度继续或补充要求。", color = Grey, fontSize = 13.sp)
                    }
                }
            }
        }
        if (replay) {
            item {
                SelectionContainer { Text("任务 ID：" + plan.taskId, color = Grey, fontSize = 11.sp, lineHeight = 16.sp) }
            }
        } else if (plan.running || plan.canResume || terminal) {
            item(key = "controls") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (plan.running) TextButton(onClick = onPause) { Text("暂停接管", color = Link) }
                    if (plan.canResume) TextButton(onClick = onResume) { Text("继续执行", color = Link) }
                    if (!plan.running) TextButton(onClick = onDetail) { Text("查看回放", color = Grey) }
                }
            }
        }
    }
}

@Composable
private fun TimelineSection(
    steps: List<PlanTimelineStep>, progress: LiveProgressUiState, replay: Boolean,
    current: PlanStatus?,
) {
    val terminal = progress.isTerminal
    // A terminal task auto-collapses; a reader who expanded it can reopen while mounted.
    var open by remember(terminal, progress.expanded) { mutableStateOf(progress.expanded && !terminal) }
    LaunchedEffect(terminal) { if (terminal) open = false }
    val label = when {
        current != null -> CloudDisplay.text(current.stageLabel, "正在执行") + if (current.step > 0) " · 第 " + current.step + " 步" else ""
        steps.isEmpty() -> "准备执行"
        else -> "第 ${steps.first().step}–${steps.last().step} 步"
    } + steps.webCaption() + if (progress.isTerminal) " · 已结束" else ""
    val reduced = MikaTheme.reduceMotion
    Column(Modifier.then(if (open || replay) Modifier.fillMaxWidth() else Modifier)
        .clip(Card).background(Mist)
        .animateContentSize(if (reduced) snap() else spring(dampingRatio = .95f, stiffness = 660f))) {
        Row(Modifier.semantics { stateDescription = if (open) "已展开" else "已收起" }
            .clickable(role = Role.Button) { open = !open }.padding(horizontal = 14.dp, vertical = 13.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (current != null) {
                val pulse = ambientPhase(true)
                Canvas(Modifier.size(19.dp)) {
                    val p = pulse?.let { 1f - kotlin.math.abs(it.value * 2f - 1f) } ?: .5f
                    drawCircle(Glow.copy(alpha = .2f * (1f - p)), radius = (6f + 3f * p).dp.toPx())
                    drawCircle(Glow, radius = 4.dp.toPx())
                }
            } else if (open || replay) Icon(MikaIcons.ListChecks, null, tint = Link, modifier = Modifier.size(18.dp))
            Column(Modifier.weight(1f, fill = open || replay)) {
                if (replay) Text(CloudDisplay.text(steps.firstOrNull()?.stageLabel.orEmpty(), "步骤记录"), color = Ink,
                    fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(label, color = if (current != null) Ink else Grey, fontSize = if (current != null) 15.sp else 13.sp,
                    lineHeight = 20.sp, fontWeight = if (current != null) FontWeight.SemiBold else FontWeight.Medium)
            }
            Icon(MikaIcons.Chevron, null, tint = Grey, modifier = Modifier.size(16.dp).graphicsLayer {
                rotationZ = if (open) 90f else 0f
            })
        }
        if (open) {
            Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 4.dp)) {
                steps.forEachIndexed { index, step -> TimelineNode(step, last = index == steps.lastIndex && current == null, replay = replay) }
                if (current != null) ActiveThought(current)
                else if (progress.lastResult.isNotBlank()) Text(progress.lastResult, color = Grey, fontSize = 12.sp,
                    lineHeight = 17.sp, modifier = Modifier.padding(start = 2.dp, bottom = 8.dp))
            }
        }
    }
}

@Composable
private fun TimelineNode(step: PlanTimelineStep, last: Boolean, replay: Boolean) {
    val web = step.webLabel()
    val success = step.result == "已执行" || step.result == "手机已复核"
    val divider = canvasColors.divider
    Row(Modifier.fillMaxWidth().drawBehind {
        if (!last) {
            val x = 10.dp.toPx()
            drawLine(divider, Offset(x, 22.dp.toPx()), Offset(x, size.height), 1.dp.toPx())
        }
    }, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(20.dp).background(if (web != null || success) canvasColors.icon
            else canvasColors.bubble, CircleShape), contentAlignment = Alignment.Center) {
            when {
                web != null -> Icon(MikaIcons.Globe, "联网查证", tint = Link, modifier = Modifier.size(16.dp))
                success -> Icon(MikaIcons.Check, "已执行", tint = Link, modifier = Modifier.size(14.dp))
                else -> Spacer(Modifier.size(6.dp).background(Grey, CircleShape))
            }
        }
        Column(Modifier.weight(1f).padding(bottom = 15.dp)) {
            val summary = CloudDisplay.text(step.thoughtSummary, CloudDisplay.text(step.stageLabel, "任务进度"))
            Text(summary, color = Ink, fontSize = 15.sp, lineHeight = 22.sp)
            val details = listOfNotNull("第 ${step.step} 步", web, step.action, step.result)
                .map { CloudDisplay.text(it, "") }.filter { it.isNotBlank() && it != summary }.distinct()
            if (replay || web != null || !success && step.result.isNotBlank())
                Text(details.joinToString(" · "), color = Grey, fontSize = 12.sp, lineHeight = 18.sp,
                    modifier = Modifier.padding(top = 3.dp))
        }
    }
}

/** Only public, filtered status summaries from the plan projection are visible on this surface. */
@Composable
private fun ActiveThought(plan: PlanStatus) {
    val animation = ambientPhase(true)
    val phase = animation ?: remember { mutableFloatStateOf(.5f) }
    val motion = animation != null
    val text = CloudDisplay.text(plan.thoughtSummary.ifBlank { plan.message }, "正在核对进度")
    val web = plan.timeline.lastOrNull()?.webLabel()
    val track = canvasColors.stroke
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Canvas(Modifier.size(23.dp)) {
                val p = phase.value
                drawCircle(Glow.copy(alpha = .24f * (1f - p)), radius = (5f + 6f * p).dp.toPx())
                drawCircle(Glow, radius = 4.5.dp.toPx())
            }
            val shimmer = if (!motion) Modifier else Modifier.graphicsLayer {
                compositingStrategy = CompositingStrategy.Offscreen
            }.drawWithContent {
                drawContent()
                val x = phase.value * size.width * 1.5f - size.width * .25f
                val half = maxOf(1f, size.width * .22f)
                drawRect(Brush.horizontalGradient(
                    listOf(Color.Transparent, Glow.copy(alpha = .73f), Color.Transparent), x - half, x + half),
                    blendMode = BlendMode.SrcAtop)
            }
            Text(text, color = Ink, fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f).then(shimmer))
        }
        Canvas(Modifier.fillMaxWidth().height(2.dp).clip(CircleShape)) {
            val x = (phase.value * 1.8f - .4f) * size.width
            val half = maxOf(1f, .4f * size.width)
            drawRect(track)
            drawRect(Brush.horizontalGradient(listOf(Color.Transparent, Glow, Color(0xff66cfff), Color.Transparent),
                x - half, x + half))
        }
        if (web != null) Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(MikaIcons.Globe, null, tint = Link, modifier = Modifier.size(15.dp))
            Text(web, color = Grey, fontSize = 13.sp, lineHeight = 18.sp)
        }
    }
}
