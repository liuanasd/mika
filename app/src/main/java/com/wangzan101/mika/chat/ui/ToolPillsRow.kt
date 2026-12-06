package com.wangzan101.mika.chat.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wangzan101.mika.core.assembly.knownTools
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.ui.ToolLabels
import com.wangzan101.mika.ui.components.DirectionalIcon
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaShapes
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import java.util.Locale

private val PillShape = RoundedCornerShape(10.dp)
private val ThinkingBoxShape = RoundedCornerShape(10.dp)
private val ToolPillText = MikaType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium)
private val ThinkingPreviewText = MikaType.Caption.copy(fontSize = 12.sp, lineHeight = 17.sp)

internal const val TOOL_CAPSULES_FOLD_THRESHOLD = 4

internal data class ToolPillWindow(
    val activities: List<RunEvent.Activity>,
    val showRunning: Boolean,
    val collapsedCount: Int,
) {
    val totalCount: Int get() = activities.size + collapsedCount + if (showRunning) 1 else 0
}

internal object ToolPillFormat {
    private val labels by lazy { ToolLabels(knownTools()) }

    fun displayName(rawName: String): String = labels.label(rawName)

    fun visiblePills(
        activities: List<RunEvent.Activity>,
        liveTool: String?,
        expanded: Boolean,
        threshold: Int = TOOL_CAPSULES_FOLD_THRESHOLD,
    ): ToolPillWindow {
        val showRunning = !liveTool.isNullOrBlank()
        val total = activities.size + if (showRunning) 1 else 0
        if (expanded || total <= threshold) {
            return ToolPillWindow(activities = activities, showRunning = showRunning, collapsedCount = 0)
        }
        val keepCompleted = if (showRunning) 2 else 3
        val visible = activities.takeLast(keepCompleted)
        return ToolPillWindow(
            activities = visible,
            showRunning = showRunning,
            collapsedCount = (activities.size - visible.size).coerceAtLeast(0),
        )
    }

    fun durationLabel(ms: Long): String? = when {
        ms <= 0L -> null
        ms < 100L -> "${ms}ms"
        ms < 60_000L -> String.format(Locale.US, "%.1fs", ms / 1000.0)
        else -> {
            val totalSec = ms / 1000L
            "%dm%02ds".format(totalSec / 60L, totalSec % 60L)
        }
    }

    fun latestLine(raw: String?): String? =
        raw?.lineSequence()
            ?.map { it.trim() }
            ?.lastOrNull { it.isNotEmpty() }

    fun completedCapsuleText(label: String, durationMs: Long, failed: Boolean): String {
        val mark = if (failed) "✕" else "✓"
        val dur = durationLabel(durationMs)
        return if (dur != null) "$mark $label · $dur" else "$mark $label"
    }

    fun runningCapsuleText(label: String): String = "正在运行：$label"
}

/**
 * Gemini-style compact tool capsules: shows completed tools (`✓ 沙盒执行 · 1.8s`) and active running tool
 * (`正在运行：沙盒执行`) without requiring the user to expand process logs.
 * Collapses calls above 4 into the most recent 3 items (or active + recent 2 while running) with a `+N 步` toggle pill.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ToolCapsulesRow(
    activities: List<RunEvent.Activity>,
    liveTool: String? = null,
    scrollableSingleRow: Boolean = false,
    stateKey: String? = null,
    onClick: (() -> Unit)? = null,
) {
    val hasRunning = !liveTool.isNullOrBlank()
    if (activities.isEmpty() && !hasRunning) return
    val c = MikaTheme.colors
    var expanded by rememberSaveable(stateKey) { mutableStateOf(false) }
    val window = remember(activities, liveTool, expanded) {
        ToolPillFormat.visiblePills(activities, liveTool, expanded)
    }
    val showCollapseToggle = expanded && (activities.size + if (hasRunning) 1 else 0) > TOOL_CAPSULES_FOLD_THRESHOLD

    @Composable
    fun CompletedPill(a: RunEvent.Activity) {
        val raw = a.mcpConnector ?: a.label
        val label = remember(raw) { ToolPillFormat.displayName(raw) }
        val text = remember(label, a.durationMs, a.failed) {
            ToolPillFormat.completedCapsuleText(label, a.durationMs, a.failed)
        }
        val bg = if (a.failed) c.badSoft else c.neutralSoft
        val fg = if (a.failed) c.bad else c.ink2
        val mod = Modifier
            .background(bg, PillShape)
            .border(0.5.dp, c.hair, PillShape)
            .clip(PillShape)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 8.dp, vertical = 3.dp)
        Text(text, mod, style = ToolPillText, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }

    @Composable
    fun RunningPill(tool: String) {
        val label = remember(tool) { ToolPillFormat.displayName(tool) }
        Row(
            Modifier
                .background(c.accentSoft, PillShape)
                .border(0.5.dp, c.accent.copy(alpha = 0.25f), PillShape)
                .clip(PillShape)
                .padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Spinner(Modifier.size(9.dp), spinning = true, track = c.accent.copy(alpha = 0.2f), head = c.accent)
            Text(
                ToolPillFormat.runningCapsuleText(label),
                style = ToolPillText,
                color = c.accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    @Composable
    fun MorePill(collapsedCount: Int) {
        Text(
            "+$collapsedCount 步",
            Modifier
                .background(c.accentSoft.copy(alpha = 0.65f), PillShape)
                .border(0.5.dp, c.accent.copy(alpha = 0.25f), PillShape)
                .clip(PillShape)
                .clickable(role = Role.Button) { expanded = true }
                .padding(horizontal = 8.dp, vertical = 3.dp)
                .testTag("tool-capsules-expand"),
            style = ToolPillText,
            color = c.accent,
            maxLines = 1,
        )
    }

    @Composable
    fun CollapsePill() {
        Text(
            "收起",
            Modifier
                .background(c.neutralSoft, PillShape)
                .border(0.5.dp, c.hair, PillShape)
                .clip(PillShape)
                .clickable(role = Role.Button) { expanded = false }
                .padding(horizontal = 8.dp, vertical = 3.dp)
                .testTag("tool-capsules-collapse"),
            style = ToolPillText,
            color = c.ink3,
            maxLines = 1,
        )
    }

    if (scrollableSingleRow) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .testTag("tool-capsules-row"),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (window.collapsedCount > 0) MorePill(window.collapsedCount)
            window.activities.forEach { CompletedPill(it) }
            if (window.showRunning) RunningPill(liveTool!!)
            if (showCollapseToggle) CollapsePill()
        }
    } else {
        FlowRow(
            Modifier.fillMaxWidth().testTag("tool-capsules-row"),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (window.collapsedCount > 0) MorePill(window.collapsedCount)
            window.activities.forEach { CompletedPill(it) }
            if (window.showRunning) RunningPill(liveTool!!)
            if (showCollapseToggle) CollapsePill()
        }
    }
}

/**
 * Collapsible thinking preview: shows a real-time rolling single line while streaming (default collapsed)
 * or a compact "思考过程 (N 字)" toggle after completion; tapping expands the full thinking text.
 */
@Composable
internal fun ThinkingDisclosure(
    thinking: String?,
    live: Boolean,
    stateKey: String? = null,
    reduceMotion: Boolean = false,
) {
    val clean = thinking?.trim().orEmpty()
    if (clean.isEmpty()) return
    val c = MikaTheme.colors
    var expanded by rememberSaveable(stateKey) { mutableStateOf(false) }
    val preview = remember(clean) { ToolPillFormat.latestLine(clean).orEmpty() }
    Column(Modifier.fillMaxWidth().testTag("thinking-disclosure")) {
        Box(
            Modifier
                .clip(PillShape)
                .background(c.neutralSoft.copy(alpha = if (live) 0.78f else 0.70f), PillShape)
                .clickable(role = Role.Button) { expanded = !expanded }
                .height(IntrinsicSize.Min),
        ) {
            if (live) {
                ThinkingParticlesShimmer(
                    active = true,
                    darkTheme = c.isDark,
                    modifier = Modifier.matchParentSize(),
                    reduceMotion = reduceMotion,
                )
            }
            Row(
                Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val header = if (live) "正在思考：$preview" else "思考过程 · ${clean.length} 字"
                Text(
                    header,
                    Modifier.weight(1f, fill = false),
                    style = ThinkingPreviewText,
                    color = if (live) c.ink2 else c.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                DirectionalIcon(
                    MikaIcons.Chevron,
                    null,
                    Modifier.size(11.dp).rotate(if (expanded) 90f else 0f),
                    tint = c.ink3,
                )
            }
        }
        if (expanded) {
            Box(
                Modifier
                    .padding(top = 4.dp)
                    .fillMaxWidth()
                    .background(c.neutralSoft, ThinkingBoxShape)
                    .border(0.5.dp, c.hair, ThinkingBoxShape)
                    .heightIn(max = 220.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                Text(clean, style = ThinkingPreviewText, color = c.ink2)
            }
        }
    }
}

/**
 * Header rendered directly above a finished answer bubble: shows compact tool pills unconditionally
 * and keeps thinking + raw action details collapsed behind a tap toggle.
 */
@Composable
internal fun CompletedProcessHeader(
    activities: List<RunEvent.Activity>,
    thinking: String?,
    stepActions: Map<Int, List<StepAction>> = emptyMap(),
    stateKey: String? = null,
    openRun: (() -> Unit)? = null,
) {
    val hasActivities = activities.isNotEmpty()
    val hasThinking = !thinking.isNullOrBlank()
    if (!hasActivities && !hasThinking) return
    val c = MikaTheme.colors
    var detailsOpen by rememberSaveable(stateKey) { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        if (hasActivities) {
            ToolCapsulesRow(
                activities = activities,
                liveTool = null,
                stateKey = stateKey?.let { "$it-pills" },
                onClick = if (stepActions.isNotEmpty() || openRun != null) ({ detailsOpen = !detailsOpen }) else null,
            )
        }
        if (detailsOpen && hasActivities) {
            val allActions = remember(stepActions, activities) {
                if (stepActions.isNotEmpty()) stepActions.values.flatten()
                else activities.map { a ->
                    val name = ToolPillFormat.displayName(a.mcpConnector ?: a.label)
                    StepAction(name, a.target, a.effect, a.failed)
                }
            }
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(c.neutralSoft, ThinkingBoxShape)
                    .border(0.5.dp, c.hair, ThinkingBoxShape)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                allActions.forEachIndexed { idx, action ->
                    val dur = activities.getOrNull(idx)?.durationMs?.let(ToolPillFormat::durationLabel)
                    val line = listOfNotNull(ChatCopy.actionLine(action), dur).joinToString(" · ")
                    Text(line, style = MikaType.Hint, color = if (action.failed) c.bad else c.ink2, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                openRun?.let { open ->
                    Text(
                        "查看完整运行记录 →",
                        Modifier.padding(top = 2.dp).clip(MikaShapes.Pill).clickable(role = Role.Button, onClick = open),
                        style = MikaType.Hint,
                        color = c.accent,
                    )
                }
            }
        }
        if (hasThinking) {
            ThinkingDisclosure(thinking = thinking, live = false, stateKey = stateKey?.let { "$it-think" })
        }
    }
}
