package com.wangzan101.mika.capsule

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wangzan101.mika.cloud.CloudDisplay
import com.wangzan101.mika.cloud.PlanStatus
import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.ui.theme.MikaTheme

private val Surface = Color(0xff101319)
private val Soft = Color(0xffccd4e2)
private val Mint = Color(0xff64e9b1)
private val Blue = Color(0xff91c5ff)
private val Coral = Color(0xffff9292)
private val Amber = Color(0xffffcb76)

@Composable
internal fun TaskIsland(
    plan: PlanStatus, geometry: IslandGeometry, summaries: Boolean,
    expanded: Boolean, folded: Boolean, editing: Boolean,
    onModelSummaryDrawn: (PlanStatus) -> Unit,
    onExpand: () -> Unit, onFold: () -> Unit, onStop: () -> Unit, onPause: () -> Unit,
    onContinue: () -> Unit, onEdit: () -> Unit, onSend: (String) -> Boolean, onDetails: () -> Unit,
) {
    val stopping = plan.state == "STOPPING"
    val active = plan.running || plan.held
    val highlight = plan.held || !plan.running
    val label = when {
        stopping -> "正在停止"
        plan.paused -> "已暂停"
        plan.held -> "需要接管"
        plan.running -> CloudDisplay.text(plan.stageLabel, "正在执行")
        plan.state == "VERIFIED_DONE" -> "已完成"
        plan.state == "CANCELLED" -> "已停止"
        else -> "未完成"
    }
    val tone = when {
        plan.held || stopping -> Amber
        plan.running -> Blue
        plan.state == "VERIFIED_DONE" -> Mint
        else -> Coral
    }
    val publicText = CloudDisplay.text(plan.thoughtSummary, "")
    val fromModel = plan.running && plan.step > 0 && plan.step == plan.modelSummaryStep && publicText.isNotBlank()
    val summary = if (fromModel) "AI · $publicText" else publicText
    val canEdit = plan.running || plan.canResume
    val showBody = expanded || editing || highlight && !folded
    val showSummary = !showBody && plan.running && summaries && summary.isNotBlank()
    val width = minOf(geometry.available, when {
        showBody -> 370f
        showSummary -> 310f
        else -> 234f + geometry.cameraGap
    })
    val keyboard = LocalSoftwareKeyboardController.current
    Column(
        Modifier.width(width.dp).heightIn(max = geometry.maxHeight.dp)
            .clip(RoundedCornerShape(23.dp)).background(Surface),
    ) {
        // The center of this row is *always* empty when it surrounds the camera.
        Row(
            Modifier.fillMaxWidth().heightIn(min = 46.dp)
                .clickable(role = Role.Button, onClickLabel = if (expanded) "收起" else "查看进度") {
                    keyboard?.hide()
                    if (!active) onDetails() else onExpand()
                }.padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                val brightness = if (!MikaTheme.reduceMotion && !highlight) {
                    val transition = rememberInfiniteTransition(label = "activity")
                    val intensity by transition.animateFloat(
                        initialValue = .42f, targetValue = 1f,
                        animationSpec = infiniteRepeatable(tween(850), RepeatMode.Reverse), label = "pulse",
                    )
                    intensity
                } else 1f
                Box(Modifier.size(7.dp).alpha(brightness).background(tone, CircleShape))
                Spacer(Modifier.width(6.dp))
                Text(label, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(geometry.cameraGap.dp))
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End) {
                if (plan.step > 0) {
                    Text("第 " + plan.step + " 步", Modifier.weight(1f, fill = false),
                        color = Soft, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.width(6.dp))
                }
                if (active) Pill("停止", Coral) { keyboard?.hide(); onStop() }
                else Pill("收起", Soft, onFold)
            }
        }
        if (showSummary) {
            // Paint the current step directly. A fading-out sentence must never appear
            // beneath another step number or count as a draw of the incoming sentence.
            Text(summary, Modifier.fillMaxWidth().height(48.dp)
                .clickable(role = Role.Button, onClick = onExpand).padding(horizontal = 16.dp)
                .drawWithContent {
                    drawContent()
                    if (fromModel && size.width > 0f && size.height > 0f) onModelSummaryDrawn(plan)
                }, fontSize = 13.sp, lineHeight = 18.sp, color = Soft, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (showBody) {
            Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
                .padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (editing) {
                    Editor(plan, onSend, onExpand)
                } else {
                    Text(
                        when {
                            plan.paused -> "继续会从当前画面恢复，已执行的操作不会撤销。"
                            plan.held -> CloudDisplay.text(plan.message, "请先在手机上处理。")
                            stopping -> "已停止后续操作，正在核对回执。"
                            !plan.running -> if (plan.state == "VERIFIED_DONE") "任务已完成，点此查看结果。" else "请查看本次结果。"
                            else -> summary.ifBlank { "正在等待下一步进度。" }
                        },
                        Modifier.fillMaxWidth().then(if (!active) Modifier.clickable(onClick = onDetails) else Modifier),
                        fontSize = 14.sp, lineHeight = 20.sp, color = if (highlight) tone else Color.White, maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (plan.held && !plan.paused && plan.canResume) {
                        Text("继续会从当前画面恢复，已执行的操作不会撤销。", color = Soft, fontSize = 12.sp)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        when {
                            plan.running -> Pill("暂停 / 我来接管", Amber, onPause)
                            plan.held && plan.canResume -> Pill("继续", Mint, onContinue)
                            else -> Pill("查看详情", Blue, onDetails)
                        }
                        if (active && canEdit) Pill("补充一句", Blue, onEdit)
                        if (active) Pill("收起", Soft, if (plan.held) onFold else onExpand)
                    }
                    if (expanded) {
                        plan.timeline.takeLast(5).asReversed().forEach { step ->
                            Column(Modifier.fillMaxWidth().background(Color.White.copy(alpha = .07f),
                                RoundedCornerShape(12.dp)).padding(10.dp)) {
                                Text("第 " + step.step + " 步 · " + CloudDisplay.text(step.stageLabel, "执行中"),
                                    fontWeight = FontWeight.SemiBold, color = Blue, fontSize = 12.sp)
                                val line = listOf(step.thoughtSummary, step.action, step.result)
                                    .map { CloudDisplay.text(it, "") }.filter(String::isNotBlank).distinct().joinToString(" · ")
                                if (line.isNotBlank()) Text(line, fontSize = 13.sp, lineHeight = 18.sp, color = Soft)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Pill(label: String, color: Color, onTap: () -> Unit) {
    Box(Modifier.heightIn(min = 40.dp).clickable(role = Role.Button, onClick = onTap),
        contentAlignment = Alignment.Center) {
        Text(label, Modifier.background(color.copy(alpha = .15f), CircleShape)
            .padding(horizontal = 10.dp, vertical = 5.dp), color = color,
            fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun Editor(plan: PlanStatus, onSend: (String) -> Boolean, onClose: () -> Unit) {
    var draft by remember(plan.taskId) { mutableStateOf("") }
    var rejected by remember(plan.taskId) { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    BasicTextField(
        value = draft, onValueChange = { draft = it; rejected = false },
        modifier = Modifier.focusRequester(focus).fillMaxWidth()
            .background(Color.White.copy(alpha = .1f), RoundedCornerShape(12.dp)).padding(12.dp)
            .semantics { contentDescription = "补充指令" },
        textStyle = TextStyle(color = Color.White, fontSize = 15.sp), cursorBrush = SolidColor(Blue), maxLines = 3,
        decorationBox = { inner -> Box { if (draft.isEmpty()) Text("补充一句…", color = Soft); inner() } },
    )
    LaunchedEffect(Unit) {
        withFrameNanos { }
        focus.requestFocus()
        keyboard?.show()
    }
    Text(if (rejected) "未能提交，请核对内容与任务状态。" else "会保留当前进度并调整目标，已执行的操作不会撤销。",
        color = if (rejected) Coral else Soft, fontSize = 12.sp, lineHeight = 17.sp)
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Pill("取消", Soft) { keyboard?.hide(); onClose() }
        Pill("提交补充", Mint) {
            if (!CloudApi.validIntent(draft.trim())) rejected = true
            else {
                keyboard?.hide()
                rejected = !onSend(draft.trim())
            }
        }
    }
}
