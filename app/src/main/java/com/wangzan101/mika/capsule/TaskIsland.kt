package com.wangzan101.mika.capsule

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wangzan101.mika.cloud.CloudDisplay
import com.wangzan101.mika.cloud.InputModePill
import com.wangzan101.mika.cloud.PlanPrivacy
import com.wangzan101.mika.cloud.PlanStatus
import com.wangzan101.mika.cloud.SecondarySession
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaTheme
import kotlinx.coroutines.delay
import java.util.Locale

/** Renders the existing public plan projection, never raw traces or screen contents. */
@Composable
internal fun TaskIsland(
    tools: IslandTools,
    plan: PlanStatus, geometry: IslandGeometry, summaries: Boolean,
    expanded: Boolean, folded: Boolean, editing: Boolean, fading: Boolean,
    onModelSummaryDrawn: (PlanStatus) -> Unit,
    onExpand: () -> Unit, onFold: () -> Unit, onStop: () -> Unit, onPause: () -> Unit,
    onContinue: () -> Unit, onEdit: () -> Unit, onSend: (String) -> Boolean,
    onMain: () -> Unit, onDetails: () -> Unit, onQueue: (String) -> Boolean,
    onToggleDisplay: () -> Unit = onMain,
) {
    val onSecondary by SecondarySession.active.collectAsState()
    val switchState by SecondarySession.switchState.collectAsState()
    val switchingDisplay = switchState is SecondarySession.DisplaySwitchState.Switching
    val switchFailure = (switchState as? SecondarySession.DisplaySwitchState.Failed)?.reason
    val displayToggleLabel = if (switchingDisplay) "正在切换…" else SecondarySession.toggleDisplayLabel(onSecondary)
    val safeToggleDisplay: () -> Unit = { if (!switchingDisplay) onToggleDisplay() }
    val editor = editing && plan.paused && plan.canResume && !plan.groupedFolder
    val controls = expanded && plan.running && !editing
    val active = plan.held || plan.running
    val stopping = plan.state == "STOPPING"
    val success = plan.verifiedOutcome
    val next by tools.ready.collectAsState()
    val lookup = plan.timeline.lastOrNull()?.takeIf {
        plan.running && it.step == plan.step && it.action.isEmpty() && it.thoughtSummary == plan.thoughtSummary
    }?.webSearchStatus
    val web = lookup == "searching" || lookup == "fetching"
    val research = plan.running && plan.stageLabel == "深度探索"
    val title = when {
        editor -> "中途转向"
        stopping -> "正在停止"
        plan.paused -> "已暂停"
        plan.held && !plan.resumeAllowed -> "已遵守禁令"
        plan.held -> "需要接管"
        research -> "深度探索"
        web -> if (lookup == "fetching") "查阅资料" else "联网查证"
        plan.running -> CloudDisplay.text(plan.stageLabel, "正在执行")
        else -> plan.outcomeLabel
    }
    val tone = when {
        editor || web -> IslandInk.cyan
        plan.paused -> IslandInk.silver
        plan.held -> IslandInk.gold
        plan.running -> IslandInk.blue
        success -> IslandInk.mint
        stopping || plan.state == "CANCELLED" -> IslandInk.silver
        else -> IslandInk.coral
    }
    val message = if (summaries && plan.running) CloudDisplay.text(plan.thoughtSummary, "") else ""
    val fromModel = message.isNotBlank() && plan.modelSummaryStep == plan.step && plan.step > 0
    // Keep the ordinary capsule one row high. A genuine summary or live lookup gets one
    // additional line outside the camera band, not a duplicate progress template.
    val liveLine = !geometry.fullscreenCompact && !controls && !editing && (fromModel || web || research)
    val panel = editor || controls || plan.held && !folded || !active && !stopping
    val targetWidth = when {
        panel || tools.listening -> 386f
        liveLine -> 322f
        else -> 222f + geometry.cameraGap
    }
    val motion = islandMotion(plan.running && !editing)
    val keyboard = LocalSoftwareKeyboardController.current
    val reduced = MikaTheme.reduceMotion
    val opacity by animateFloatAsState(if (fading) 0f else 1f,
        animationSpec = tween(if (reduced) 0 else 260), label = "island-exit")
    val toggle = {
        keyboard?.hide()
        when {
            editor || plan.running || folded -> onExpand()
            plan.held -> onFold()
            !stopping -> onDetails()
            else -> Unit
        }
    }
    val width = minOf(geometry.available, targetWidth)
    // Keep the rounded shape and center camera lane aligned during width transitions.
    Column(
        Modifier.heightIn(max = geometry.maxHeight.dp)
            .graphicsLayer { alpha = opacity }
            .islandGlass(tone, compact = !panel && !liveLine, phase = motion)
            .islandSpring(panel || tools.listening, ambient = motion != null, voice = tools.listening)
            .width(width.dp)
            .testTag("mika-island"),
    ) {
        IslandHeader(
            plan, title, tone, motion, geometry.cameraGap, editor, controls, web, folded, success,
            tools = tools,
            onToggle = toggle, onFold = onFold, onStop = onStop,
        )
        IslandWave(tools)
        if ((panel || liveLine) && (!tools.listening || editor)) {
            key(plan.taskId, plan.goalRevision, editor, plan.state, controls) {
                Column(
                    Modifier.fillMaxWidth().weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                        .padding(start = 13.dp, end = 13.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(9.dp),
                ) {
                    if (controls || editor || plan.paused && plan.canResume)
                        InputModePill(tools.plans, dark = true, modifier = Modifier.align(Alignment.CenterHorizontally))
                    when {
                        editor -> {
                            Text("保留当前已收集事实（v" + plan.goalRevision + "）",
                                color = IslandInk.silver, fontSize = 13.sp, lineHeight = 18.sp)
                            IslandEditor(tools, onSend, onQueue)
                        }
                        plan.running -> {
                            val line = message.ifBlank {
                                if (web) "正在查找公开资料…" else if (summaries) "正在核对下一步…" else ""
                            }
                            if (line.isNotBlank()) {
                                val previous = if (controls && summaries) plan.timeline.getOrNull(plan.timeline.size - 2)
                                    ?.takeIf { it.step < plan.step }?.let { CloudDisplay.text(it.thoughtSummary, "") }
                                    ?.takeIf { it.isNotBlank() && it != line } else null
                                CurrentLine(plan, line, fromModel, motion, controls, onModelSummaryDrawn, onExpand)
                                if (previous != null) {
                                    Text(previous, color = IslandInk.faint.copy(alpha = .88f),
                                        fontSize = 13.sp, lineHeight = 19.sp, maxLines = 6,
                                        overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (web || controls) IslandLight(tone, motion)
                            if (controls) {
                                IslandAskButton(tools, Modifier.fillMaxWidth(), hint = true)
                                SecondaryPreviewPanel(motion, onSwitchToMain = safeToggleDisplay)
                                if (!switchFailure.isNullOrBlank()) {
                                    Text(
                                        "切屏提示：$switchFailure",
                                        color = IslandInk.gold,
                                        fontSize = 12.sp,
                                        lineHeight = 17.sp,
                                    )
                                }
                                RunningActions(
                                    onPause = onPause,
                                    onEdit = onEdit.takeUnless { plan.groupedFolder },
                                    displayLabel = displayToggleLabel,
                                    onToggleDisplay = safeToggleDisplay,
                                    onStop = onStop,
                                )
                            }
                        }
                        plan.held -> {
                            Handoff(plan, onContinue, onEdit, displayToggleLabel, safeToggleDisplay, onStop)
                            if (!switchFailure.isNullOrBlank()) {
                                Text(
                                    "切屏提示：$switchFailure",
                                    color = IslandInk.gold,
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp,
                                )
                            }
                            if (plan.paused && plan.canResume) IslandAskButton(tools, Modifier.fillMaxWidth(), hint = true)
                        }
                        else -> {
                            Outcome(plan, success, summaries, onDetails)
                            if (success && next) IslandButton("启动下一件", Modifier.fillMaxWidth(),
                                tint = IslandInk.mint, onClick = tools::startNext)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun IslandHeader(
    plan: PlanStatus, title: String, tone: Color, motion: State<Float>?, gap: Float,
    editor: Boolean, controls: Boolean, web: Boolean, folded: Boolean, success: Boolean,
    tools: IslandTools,
    onToggle: () -> Unit, onFold: () -> Unit, onStop: () -> Unit,
) {
    val icon = when {
        editor -> MikaIcons.Steer
        web -> MikaIcons.Globe
        plan.paused -> MikaIcons.Hand
        plan.held -> MikaIcons.Shield
        success -> MikaIcons.Check
        !plan.running -> MikaIcons.Info
        else -> null
    }
    val compact = !editor && (plan.running && !controls || plan.held && folded)
    val stopping = plan.state == "STOPPING"
    val option = when {
        editor -> "取消"
        compact -> "停"
        else -> "收起"
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 46.dp)
            .then(if (stopping) Modifier else Modifier.islandPress(tools,
                if (compact) "打开控制面板" else if (plan.held || plan.running) option else "看回放",
                onToggle, allowVoice = !editor && !plan.groupedFolder && (plan.running || plan.paused && plan.canResume)))
            .padding(horizontal = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            if (plan.running && plan.stageLabel == "深度探索") IslandPulse(tone, motion, paired = true)
            else if (icon == null) IslandPulse(tone, motion)
            else Icon(icon, null, Modifier.size(19.dp), tint = tone)
            Spacer(Modifier.width(5.dp))
            Text(title, color = IslandInk.white, fontSize = if (compact) 13.sp else 15.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        // Actual cutout bounds are supplied by OverlayHost; keep both lanes equally wide.
        Spacer(Modifier.width(gap.dp))
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.End) {
            SecondaryIndicator(motion)
            if (!editor && (plan.step > 0 || controls)) {
                StepClock(plan.step, if (controls) plan.startedAt else 0L, Modifier.weight(1f, fill = false))
            }
            if (!stopping) {
                Box(
                    Modifier.size(width = if (compact) 43.dp else 48.dp, height = 44.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .semantics { if (compact) contentDescription = "停止任务" }
                        .clickable(role = Role.Button,
                            onClick = when {
                                compact -> onStop
                                controls || editor -> onToggle
                                else -> onFold
                            }),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(option,
                        Modifier.background(if (compact) Color(0xff451e2a) else Color.Transparent,
                            RoundedCornerShape(15.dp)).padding(horizontal = 7.dp, vertical = 4.dp),
                        color = if (compact) IslandInk.coral else IslandInk.silver,
                        fontSize = if (compact) 14.sp else 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun StepClock(step: Int, startedAt: Long, modifier: Modifier) {
    var clock by remember(startedAt) { mutableStateOf("") }
    if (startedAt > 0L) {
        LaunchedEffect(startedAt) {
            while (true) {
                val seconds = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L) / 1000L
                val h = seconds / 3600
                clock = (if (h > 0) "$h:" else "") +
                    String.format(Locale.ROOT, "%02d:%02d", seconds / 60 % 60, seconds % 60)
                delay(1000L)
            }
        }
    }
    val text = listOf(if (step > 0) "第 $step 步" else "", clock).filter(String::isNotBlank).joinToString(" · ")
    Text(text, modifier, color = IslandInk.silver, fontSize = 11.sp, lineHeight = 15.sp,
        maxLines = if (startedAt > 0) 2 else 1, overflow = TextOverflow.Ellipsis)
}

// Read visibility in the draw pass. During expansion a not-yet-revealed line
// must not count as a genuine model sentence drawn to the visible island.
private class LineBounds {
    var coordinates: LayoutCoordinates? = null
    fun visible(): Boolean {
        val bounds = coordinates?.takeIf { it.isAttached }?.boundsInWindow() ?: return false
        return bounds.width > 0f && bounds.height > 0f
    }
}

@Composable
private fun CurrentLine(
    plan: PlanStatus, line: String, fromModel: Boolean, motion: State<Float>?, expanded: Boolean,
    onDrawn: (PlanStatus) -> Unit, onExpand: () -> Unit,
) {
    val bounds = remember { LineBounds() }
    val disclosure = if (expanded) Modifier else Modifier.clickable(role = Role.Button, onClick = onExpand)
    val receipt = if (!fromModel) Modifier else Modifier
        .onGloballyPositioned { bounds.coordinates = it }
        .drawWithContent {
            drawContent()
            if (size.width > 0f && size.height > 0f && bounds.visible()) onDrawn(plan)
        }
    if (expanded) {
        val cotScroll = rememberScrollState()
        Box(
            Modifier.fillMaxWidth().heightIn(max = 180.dp).verticalScroll(cotScroll),
        ) {
            Text(
                line,
                Modifier.fillMaxWidth().islandSweep(motion, Color.White, text = true).then(receipt),
                fontSize = 15.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.Medium,
                color = Color(0xffdae7fb),
            )
        }
    } else {
        Text(
            line,
            Modifier.fillMaxWidth().then(disclosure)
                .islandSweep(motion, Color.White, text = true).then(receipt),
            fontSize = 13.sp,
            lineHeight = 19.sp,
            fontWeight = FontWeight.Normal,
            color = Color(0xffdae7fb),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun RunningActions(
    onPause: () -> Unit,
    onEdit: (() -> Unit)?,
    displayLabel: String,
    onToggleDisplay: () -> Unit,
    onStop: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        IslandButton("暂停接管", Modifier.weight(1f), icon = MikaIcons.Hand, onClick = onPause)
        if (onEdit != null) IslandButton("追加一句", Modifier.weight(1f), icon = MikaIcons.Message, onClick = onEdit)
        IslandButton(displayLabel, Modifier.weight(1f), icon = MikaIcons.Home, onClick = onToggleDisplay)
        IslandButton("停止", Modifier.weight(.8f), tint = IslandInk.coral, icon = MikaIcons.Stop,
            fill = Color(0xff461e29), onClick = onStop)
    }
}

@Composable
private fun Handoff(
    plan: PlanStatus,
    onContinue: () -> Unit,
    onEdit: () -> Unit,
    displayLabel: String,
    onToggleDisplay: () -> Unit,
    onStop: () -> Unit,
) {
    // Prefer the controller's public reason. Do not infer S1/S2 from a task name or a screen.
    val text = when {
        plan.unresolved -> "之前的操作结果待核实，未重复执行。"
        plan.paused && plan.groupedFolder -> "请在主画布修改分组。离开 Mika 会停止本次目录操作。"
        plan.paused -> "你可自由操作手机"
        !plan.resumeAllowed -> "已遵守你的禁令，不能继续执行该操作。"
        else -> CloudDisplay.text(plan.message, "请你亲自处理后再继续。")
    }
    Text(text, color = IslandInk.white, fontSize = 15.sp, lineHeight = 22.sp)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (plan.canResume) {
            IslandButton(if (plan.paused) "继续执行" else "我已处理，继续",
                Modifier.weight(if (plan.paused) 1.1f else 1.46f), tint = Color(0xff10151e),
                fill = if (plan.paused) IslandInk.white else IslandInk.gold, onClick = onContinue)
        }
        if (plan.paused && plan.canResume && !plan.groupedFolder) {
            IslandButton("追加一句", Modifier.weight(1f), onClick = onEdit)
        } else {
            IslandButton(displayLabel, Modifier.weight(1f), onClick = onToggleDisplay)
        }
        IslandButton("停止", Modifier.weight(.68f), tint = IslandInk.coral, onClick = onStop)
    }
}

@Composable
private fun Outcome(plan: PlanStatus, success: Boolean, summaries: Boolean, onDetails: () -> Unit) {
    val detail = remember(plan.taskId, plan.message, summaries) {
        if (!summaries) "" else CloudDisplay.text(plan.message, "").removePrefix("已核对：")
            .takeIf { PlanPrivacy.safeLabel(it) && !PlanPrivacy.protected(it) }.orEmpty()
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (detail.isNotBlank()) {
            Text(detail, Modifier.weight(1f), color = if (success) IslandInk.white else IslandInk.silver,
                fontSize = 14.sp, lineHeight = 20.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        IslandButton("回主屏看回放", if (detail.isBlank()) Modifier.fillMaxWidth() else Modifier.width(105.dp),
            tint = if (success) IslandInk.mint else IslandInk.white, onClick = onDetails)
    }
}
