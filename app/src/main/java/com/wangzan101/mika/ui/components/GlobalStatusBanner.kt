package com.wangzan101.mika.ui.components

import android.graphics.Bitmap
import android.graphics.Rect
import android.view.Display
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import com.wangzan101.mika.cap.phone.display.PipInput
import com.wangzan101.mika.capsule.TouchRippleLayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.core.run.ExecutionMode
import com.wangzan101.mika.task.AlertKind
import com.wangzan101.mika.task.GlobalBannerReducer
import com.wangzan101.mika.task.GlobalBannerState
import com.wangzan101.mika.ui.ToolLabels
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/** 融入灵动岛左侧圆形 Aura 图标下拉框的功能入口项。 */
data class IslandOrbAction(
    val id: String,
    val label: String,
    val onClick: () -> Unit,
)

/** 灵动岛内部流光粒子与呼吸光效边框纯数学计算（可于 JVM 单元测试验证）。 */
object IslandEffectMath {
    data class ParticlePoint(
        val xFraction: Float,
        val yFraction: Float,
        val radiusDp: Float,
        val alpha: Float,
        val colorIndex: Int,
    )

    fun particlesAt(phase: Float, count: Int = 14): List<ParticlePoint> {
        val p = phase.coerceIn(0f, 1f)
        val safeCount = count.coerceIn(1, 32)
        return List(safeCount) { i ->
            val speed = 1f + (i % 3) * 0.35f
            val seedX = (i * 0.317f) % 1f
            val x = (seedX + p * speed) % 1f
            val baseY = 0.20f + ((i * 0.43f) % 0.60f)
            val wave = (sin((x * 2f + p * 2f + i * 0.35f) * PI) * 0.12).toFloat()
            val y = (baseY + wave).coerceIn(0.12f, 0.88f)
            val radius = 1.6f + (i % 4) * 0.42f
            val twinkle = 0.22f + 0.50f * (0.5f + 0.5f * sin((p * 4f + i * 0.7f) * PI).toFloat())
            ParticlePoint(
                xFraction = x,
                yFraction = y,
                radiusDp = radius,
                alpha = twinkle.coerceIn(0.15f, 0.78f),
                colorIndex = i % 4,
            )
        }
    }

    fun breathingBorderAlphas(breathPhase: Float): Pair<Float, Float> {
        val t = breathPhase.coerceIn(0f, 1f)
        val outerHalo = 0.18f + 0.30f * t
        val innerRim = 0.55f + 0.40f * t
        return outerHalo to innerRim
    }
}

private val AuroraPalette = listOf(
    Color(0xFF38BDF8), // cyan
    Color(0xFF6366F1), // indigo
    Color(0xFFA855F7), // violet
    Color(0xFF34D399), // emerald
)

/**
 * 全局顶部灵动岛式状态提示栏：
 * - 左侧内置圆形 Aura 图标下拉触发器（融合原悬浮球常用功能入口）+ 运行状态胶囊 + 一键中止；
 * - 内置流光粒子特效与多色呼吸发光边框；
 * - 任务完成：平滑弹出绿色完成横幅 + 轻震动反馈 + 点击返回 Aura 查看详情，3 秒后自动收起；
 * - 出错 / 需接管 / 虚拟屏白屏：弹出红/橙醒目横幅，提供「重试 / 接管 / 切到主屏继续」。
 */
@Composable
fun GlobalStatusBanner(
    state: GlobalBannerState,
    modifier: Modifier = Modifier,
    maxWidth: Dp = 360.dp,
    onStop: () -> Unit = {},
    onOpenDetails: (conversationId: String?) -> Unit = {},
    onRetry: (goal: String, conversationId: String?) -> Unit = { _, _ -> },
    onSwitchToMainScreen: (goal: String?, conversationId: String?) -> Unit = { _, _ -> },
    onTakeover: () -> Unit = {},
    onHandBack: (conversationId: String?) -> Unit = {},
    onResume: (conversationId: String?) -> Unit = {},
    onApproveConfirmation: (Int) -> Unit = {},
    onDeclineConfirmation: (Int) -> Unit = {},
    onDismiss: () -> Unit = {},
    quickSteerExpanded: Boolean = false,
    onToggleQuickSteer: ((Boolean) -> Unit)? = null,
    onSubmitQuickSteer: ((String) -> Unit)? = null,
    orbActions: List<IslandOrbAction> = emptyList(),
    orbDropdownExpanded: Boolean = false,
    onToggleOrbDropdown: ((Boolean) -> Unit)? = null,
    virtualPreviewFrame: Bitmap? = null,
    virtualPreviewExpanded: Boolean = false,
    onToggleVirtualPreview: ((Boolean) -> Unit)? = null,
    virtualPreviewPipInput: PipInput? = null,
    virtualPreviewTouchEnabled: Boolean = false,
    onBoundsChanged: ((Rect) -> Unit)? = null,
) {
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(state) {
        if (state is GlobalBannerState.Completed) {
            runCatching { haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove) }
            delay(3_000L)
            onDismiss()
        }
    }

    AnimatedContent(
        targetState = state,
        transitionSpec = {
            val enter = slideInVertically(
                animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow),
            ) { -it } + fadeIn(tween(180))
            val exit = slideOutVertically(
                animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
            ) { -it } + fadeOut(tween(150))
            (enter togetherWith exit).using(SizeTransform(clip = false))
        },
        contentAlignment = Alignment.TopCenter,
        modifier = modifier.onGloballyPositioned { coords ->
            if (state == GlobalBannerState.Hidden) {
                onBoundsChanged?.invoke(Rect())
            } else {
                val b = coords.boundsInWindow()
                onBoundsChanged?.invoke(Rect(b.left.roundToInt(), b.top.roundToInt(), b.right.roundToInt(), b.bottom.roundToInt()))
            }
        },
        label = "global-status-banner",
    ) { banner ->
        when (banner) {
            GlobalBannerState.Hidden -> Spacer(Modifier.size(0.dp))
            is GlobalBannerState.Running -> RunningIsland(
                banner = banner,
                maxWidth = maxWidth,
                quickSteerExpanded = quickSteerExpanded,
                onToggleQuickSteer = onToggleQuickSteer,
                onSubmitQuickSteer = onSubmitQuickSteer,
                orbActions = orbActions,
                orbDropdownExpanded = orbDropdownExpanded,
                onToggleOrbDropdown = onToggleOrbDropdown,
                virtualPreviewFrame = virtualPreviewFrame,
                virtualPreviewExpanded = virtualPreviewExpanded,
                onToggleVirtualPreview = onToggleVirtualPreview,
                virtualPreviewPipInput = virtualPreviewPipInput,
                virtualPreviewTouchEnabled = virtualPreviewTouchEnabled,
                onSwitchToMainScreen = { onSwitchToMainScreen(null, banner.conversationId) },
                onStop = onStop,
                onOpen = onOpenDetails,
            )
            is GlobalBannerState.Completed -> CompletedIsland(banner, maxWidth, onOpenDetails)
            is GlobalBannerState.Alert -> if (banner.kind == AlertKind.TakeoverActive) {
                TakeoverActiveIsland(
                    banner = banner,
                    maxWidth = maxWidth,
                    onHandBack = onHandBack,
                    onStop = onStop,
                )
            } else {
                AlertIsland(
                    banner = banner,
                    maxWidth = maxWidth,
                    onRetry = onRetry,
                    onSwitchToMainScreen = onSwitchToMainScreen,
                    onTakeover = onTakeover,
                    onResume = onResume,
                    onStop = onStop,
                    onApproveConfirmation = onApproveConfirmation,
                    onDeclineConfirmation = onDeclineConfirmation,
                    onOpen = onOpenDetails,
                    onDismiss = onDismiss,
                )
            }
        }
    }
}

@Composable
private fun DynamicIslandShell(
    shape: RoundedCornerShape,
    tintColor: Color,
    fallbackAlpha: Float = 0.92f,
    maxWidth: Dp,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val reduceMotion = MikaTheme.reduceMotion
    val flowPhase: Float
    val breathPhase: Float
    if (reduceMotion) {
        flowPhase = 0.25f
        breathPhase = 0.6f
    } else {
        val transition = rememberInfiniteTransition(label = "island-aurora")
        flowPhase = transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(durationMillis = 4_200, easing = LinearEasing), RepeatMode.Restart),
            label = "island-particles-flow",
        ).value
        breathPhase = transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(durationMillis = 1_600), RepeatMode.Reverse),
            label = "island-border-breath",
        ).value
    }
    val particles = remember(flowPhase) { IslandEffectMath.particlesAt(flowPhase, count = 14) }
    val (outerAlpha, innerAlpha) = remember(breathPhase) { IslandEffectMath.breathingBorderAlphas(breathPhase) }

    Box(
        modifier
            .widthIn(max = maxWidth)
            .mikaFrostedGlass(shape = shape, tintColor = tintColor, edgeColor = Color.Transparent, fallbackAlpha = fallbackAlpha),
    ) {
        Canvas(Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            if (w <= 1f || h <= 1f) return@Canvas
            val outline = shape.createOutline(size, layoutDirection, this)
            // 内部流动极光光带
            val bandCenter = (-0.25f + flowPhase * 1.5f) * w
            drawOutline(
                outline = outline,
                brush = Brush.linearGradient(
                    colors = listOf(
                        Color.Transparent,
                        AuroraPalette[0].copy(alpha = 0.11f),
                        AuroraPalette[2].copy(alpha = 0.13f),
                        AuroraPalette[3].copy(alpha = 0.10f),
                        Color.Transparent,
                    ),
                    start = Offset(bandCenter - w * 0.45f, 0f),
                    end = Offset(bandCenter + w * 0.45f, h),
                ),
            )
            // 内部流光粒子
            particles.forEach { pt ->
                val baseColor = AuroraPalette[pt.colorIndex]
                val cx = pt.xFraction * w
                val cy = pt.yFraction * h
                val r = pt.radiusDp.dp.toPx()
                drawCircle(
                    color = baseColor.copy(alpha = pt.alpha * 0.35f),
                    radius = r * 2.2f,
                    center = Offset(cx, cy),
                )
                drawCircle(
                    color = baseColor.copy(alpha = pt.alpha),
                    radius = r,
                    center = Offset(cx, cy),
                )
            }
            // 呼吸渐变外晕 + 锐利内边框
            val borderShift = flowPhase * w
            val rimBrush = Brush.linearGradient(
                colors = listOf(
                    AuroraPalette[0].copy(alpha = innerAlpha),
                    AuroraPalette[1].copy(alpha = innerAlpha),
                    AuroraPalette[2].copy(alpha = innerAlpha),
                    AuroraPalette[3].copy(alpha = innerAlpha),
                ),
                start = Offset(borderShift - w * 0.5f, 0f),
                end = Offset(borderShift + w * 0.9f, h),
            )
            val haloBrush = Brush.linearGradient(
                colors = AuroraPalette.map { it.copy(alpha = outerAlpha) },
                start = Offset(borderShift - w * 0.5f, 0f),
                end = Offset(borderShift + w * 0.9f, h),
            )
            drawOutline(outline = outline, brush = haloBrush, style = Stroke(width = 3.6.dp.toPx()))
            drawOutline(outline = outline, brush = rimBrush, style = Stroke(width = 1.4.dp.toPx()))
        }
        content()
    }
}

@Composable
private fun RunningIsland(
    banner: GlobalBannerState.Running,
    maxWidth: Dp,
    quickSteerExpanded: Boolean,
    onToggleQuickSteer: ((Boolean) -> Unit)?,
    onSubmitQuickSteer: ((String) -> Unit)?,
    orbActions: List<IslandOrbAction>,
    orbDropdownExpanded: Boolean,
    onToggleOrbDropdown: ((Boolean) -> Unit)?,
    virtualPreviewFrame: Bitmap?,
    virtualPreviewExpanded: Boolean,
    onToggleVirtualPreview: ((Boolean) -> Unit)?,
    virtualPreviewPipInput: PipInput?,
    virtualPreviewTouchEnabled: Boolean,
    onSwitchToMainScreen: () -> Unit,
    onStop: () -> Unit,
    onOpen: (String?) -> Unit,
) {
    val c = MikaTheme.colors
    var nowMs by remember(banner.startedAtMs) { mutableLongStateOf(System.currentTimeMillis()) }
    var draft by rememberSaveable(banner.conversationId) { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val canQuickSteer = onToggleQuickSteer != null && onSubmitQuickSteer != null
    LaunchedEffect(banner.startedAtMs) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }
    LaunchedEffect(quickSteerExpanded) {
        if (quickSteerExpanded) {
            runCatching {
                focusRequester.requestFocus()
                keyboard?.show()
            }
        }
    }
    val pulse = rememberInfiniteTransition(label = "running-dot").animateFloat(
        initialValue = 0.45f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(800), RepeatMode.Reverse),
        label = "dot-alpha",
    ).value
    val canVirtualPreview = banner.mode == ExecutionMode.VirtualDisplay && onToggleVirtualPreview != null
    val isSandboxMode = banner.mode == ExecutionMode.ComputeSandbox
    val modeTag = when (banner.mode) {
        ExecutionMode.MainScreen -> "主屏"
        ExecutionMode.VirtualDisplay -> if (canVirtualPreview) (if (virtualPreviewExpanded) "副屏 ▴" else "副屏 ▾") else "副屏"
        ExecutionMode.ComputeSandbox -> "☁ 沙盒"
    }
    val sandboxCyan = Color(0xFF06B6D4)
    val shape = RoundedCornerShape(22.dp)
    fun submitDraft() {
        val cleaned = draft.trim()
        if (cleaned.isEmpty()) return
        draft = ""
        onSubmitQuickSteer?.invoke(cleaned)
    }
    DynamicIslandShell(
        shape = shape,
        tintColor = c.surface,
        maxWidth = maxWidth,
        modifier = Modifier.testTag("global-banner-running"),
    ) {
        Column(
            Modifier
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // 左侧融入圆形 Aura 图标 + 下拉菜单选择器（替代独立悬浮球）
                if (orbActions.isNotEmpty() && onToggleOrbDropdown != null) {
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (orbDropdownExpanded) c.accent.copy(alpha = 0.22f) else c.accentSoft)
                            .clickable { onToggleOrbDropdown(!orbDropdownExpanded) }
                            .padding(start = 4.dp, end = 6.dp, top = 3.dp, bottom = 3.dp)
                            .testTag("global-banner-orb-trigger"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Box(contentAlignment = Alignment.BottomEnd) {
                            MikaLogo(size = 20.dp, corner = 10.dp)
                            Box(
                                Modifier
                                    .size(7.dp)
                                    .alpha(pulse)
                                    .clip(CircleShape)
                                    .background(if (quickSteerExpanded) c.warn else c.ok),
                            )
                        }
                        Text(
                            if (orbDropdownExpanded) "▴" else "▾",
                            style = MikaType.Caption.copy(fontWeight = FontWeight.Bold),
                            color = c.accent,
                        )
                    }
                } else {
                    Box(Modifier.size(8.dp).alpha(pulse).clip(CircleShape).background(if (quickSteerExpanded) c.warn else c.ok))
                }
                Row(
                    Modifier
                        .weight(1f, fill = false)
                        .clickable {
                            when {
                                canQuickSteer && banner.mode == ExecutionMode.MainScreen -> onToggleQuickSteer?.invoke(!quickSteerExpanded)
                                canVirtualPreview -> onToggleVirtualPreview?.invoke(!virtualPreviewExpanded)
                                else -> onOpen(banner.conversationId)
                            }
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val badgeBg = when {
                        isSandboxMode -> sandboxCyan.copy(alpha = 0.16f)
                        virtualPreviewExpanded && canVirtualPreview -> c.accent.copy(alpha = 0.22f)
                        else -> c.accentSoft
                    }
                    val badgeFg = if (isSandboxMode) sandboxCyan else c.accent
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(badgeBg)
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                            .testTag("global-banner-mode-badge"),
                    ) {
                        Text(modeTag, style = MikaType.Caption.copy(fontWeight = FontWeight.SemiBold), color = badgeFg)
                    }
                    val displayStepLabel = remember(banner.stepLabel) { ToolLabels.localizeStepLabel(banner.stepLabel) }
                    Text(
                        if (quickSteerExpanded) "已暂停 · 输入补充指令" else displayStepLabel,
                        Modifier.weight(1f, fill = false),
                        style = MikaType.Caption,
                        color = if (quickSteerExpanded) c.warn else c.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    GlobalBannerReducer.formatElapsed(nowMs - banner.startedAtMs),
                    style = MikaType.Caption,
                    color = c.ink3,
                )
                if (canQuickSteer && !quickSteerExpanded && banner.mode != ExecutionMode.MainScreen) {
                    BannerActionChip("插话", c.accent, c.accentSoft) {
                        onToggleQuickSteer?.invoke(true)
                    }
                }
                Box(
                    Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(c.bad.copy(alpha = 0.14f))
                        .clickable { onStop() }
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                        .testTag("global-banner-stop"),
                ) {
                    Text("中止", style = MikaType.Caption.copy(fontWeight = FontWeight.SemiBold), color = c.bad)
                }
            }
            if (virtualPreviewExpanded && canVirtualPreview) {
                VirtualDisplayMiniPreview(
                    frame = virtualPreviewFrame,
                    pipInput = virtualPreviewPipInput,
                    touchEnabled = virtualPreviewTouchEnabled,
                    onSwitchToMainScreen = onSwitchToMainScreen,
                    onOpenAura = { onOpen(banner.conversationId) },
                    onCollapse = { onToggleVirtualPreview?.invoke(false) },
                )
            }
            if (orbDropdownExpanded && orbActions.isNotEmpty() && onToggleOrbDropdown != null) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(c.fill.copy(alpha = 0.92f))
                        .verticalScroll(rememberScrollState())
                        .padding(6.dp)
                        .testTag("global-banner-orb-dropdown"),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("快捷功能（Aura 悬浮球）", style = MikaType.Caption.copy(fontWeight = FontWeight.SemiBold), color = c.ink3)
                        Text(
                            "收起",
                            Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onToggleOrbDropdown(false) }
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                            style = MikaType.Caption,
                            color = c.accent,
                        )
                    }
                    orbActions.forEach { item ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(c.surface.copy(alpha = 0.82f))
                                .clickable {
                                    onToggleOrbDropdown(false)
                                    item.onClick()
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp)
                                .testTag("orb-dropdown-item-${item.id}"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(Modifier.size(6.dp).clip(CircleShape).background(c.accent))
                            Text(
                                item.label,
                                Modifier.weight(1f),
                                style = MikaType.Body.copy(fontWeight = FontWeight.Medium),
                                color = c.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text("›", style = MikaType.Caption, color = c.ink3)
                        }
                    }
                }
            }
            if (quickSteerExpanded && canQuickSteer) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(c.fill)
                        .padding(horizontal = 10.dp, vertical = 7.dp)
                        .testTag("global-banner-quick-steer"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    BasicTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(focusRequester)
                            .testTag("quick-steer-input"),
                        textStyle = MikaType.Body.copy(color = c.ink),
                        cursorBrush = SolidColor(c.accent),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { submitDraft() }),
                        decorationBox = { inner ->
                            if (draft.isEmpty()) {
                                Text("输入补充指令或纠正方向…", style = MikaType.Caption, color = c.ink3, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            inner()
                        },
                    )
                    BannerActionChip(
                        label = "发送",
                        textColor = if (draft.isNotBlank()) Color.White else c.ink3,
                        bg = if (draft.isNotBlank()) c.accent else c.fill,
                        onClick = ::submitDraft,
                    )
                    BannerActionChip(
                        label = if (draft.isEmpty()) "继续" else "取消",
                        textColor = if (draft.isEmpty()) c.accent else c.ink2,
                        bg = if (draft.isEmpty()) c.accentSoft else c.surface,
                        modifier = if (draft.isEmpty()) Modifier.testTag("global-banner-quick-steer-resume") else Modifier,
                        onClick = {
                            if (draft.isNotEmpty()) draft = ""
                            onToggleQuickSteer?.invoke(false)
                        },
                    )
                    if (draft.isEmpty()) {
                        BannerActionChip(
                            label = "返回App",
                            textColor = c.ink2,
                            bg = c.surface,
                            onClick = {
                                onToggleQuickSteer?.invoke(false)
                                onOpen(banner.conversationId)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CompletedIsland(
    banner: GlobalBannerState.Completed,
    maxWidth: Dp,
    onOpen: (String?) -> Unit,
) {
    val shape = RoundedCornerShape(24.dp)
    val greenBg = Color(0xFF138A5A)
    Row(
        Modifier
            .widthIn(max = maxWidth)
            .mikaFrostedGlass(shape = shape, tintColor = greenBg, edgeColor = Color.White.copy(alpha = 0.25f), fallbackAlpha = 0.94f)
            .clickable { onOpen(banner.conversationId) }
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag("global-banner-completed"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        ResultFaceBadge(
            success = true,
            size = 20.dp,
            tint = Color.White,
            fillColor = Color.White.copy(alpha = 0.20f),
            animKey = banner.completedAtMs,
        )
        Text(
            banner.summary,
            Modifier.weight(1f, fill = false),
            style = MikaType.Caption.copy(fontWeight = FontWeight.Medium),
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (banner.elapsedMs > 0L) {
            Text(GlobalBannerReducer.formatElapsed(banner.elapsedMs), style = MikaType.Caption, color = Color.White.copy(alpha = 0.85f))
        }
        Text("查看", style = MikaType.Caption.copy(fontWeight = FontWeight.Bold), color = Color.White)
    }
}

@Composable
private fun TakeoverActiveIsland(
    banner: GlobalBannerState.Alert,
    maxWidth: Dp,
    onHandBack: (String?) -> Unit,
    onStop: () -> Unit,
) {
    val c = MikaTheme.colors
    val amber = Color(0xFFF59E0B)
    val pulse = rememberInfiniteTransition(label = "takeover-dot").animateFloat(
        initialValue = 0.45f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "takeover-dot-alpha",
    ).value
    Row(
        Modifier
            .widthIn(max = maxWidth)
            .mikaFrostedGlass(
                shape = RoundedCornerShape(22.dp),
                tintColor = c.surface,
                edgeColor = amber.copy(alpha = 0.65f),
                fallbackAlpha = 0.94f,
            )
            .padding(horizontal = 10.dp, vertical = 7.dp)
            .testTag("global-banner-takeover-active"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Box(
            Modifier
                .size(8.dp)
                .alpha(pulse)
                .clip(CircleShape)
                .background(amber),
        )
        Text(
            banner.title,
            Modifier.weight(1f, fill = false),
            style = MikaType.Caption.copy(fontWeight = FontWeight.SemiBold),
            color = c.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        BannerActionChip(
            label = "我处理好了 · 继续",
            textColor = Color.White,
            bg = amber,
            modifier = Modifier.testTag("global-banner-takeover-continue"),
        ) {
            onHandBack(banner.conversationId)
        }
        BannerActionChip(
            label = "中止",
            textColor = c.bad,
            bg = c.bad.copy(alpha = 0.14f),
            modifier = Modifier.testTag("global-banner-takeover-stop"),
            onClick = onStop,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AlertIsland(
    banner: GlobalBannerState.Alert,
    maxWidth: Dp,
    onRetry: (String, String?) -> Unit,
    onSwitchToMainScreen: (String?, String?) -> Unit,
    onTakeover: () -> Unit,
    onResume: (String?) -> Unit,
    onStop: () -> Unit,
    onApproveConfirmation: (Int) -> Unit,
    onDeclineConfirmation: (Int) -> Unit,
    onOpen: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = MikaTheme.colors
    val accent = if (banner.kind == AlertKind.Error) c.bad else c.warn
    val shape = RoundedCornerShape(20.dp)
    Column(
        Modifier
            .widthIn(max = maxWidth)
            .mikaFrostedGlass(shape = shape, tintColor = c.surface, edgeColor = accent.copy(alpha = 0.45f))
            .clickable { onOpen(banner.conversationId) }
            .padding(horizontal = 12.dp, vertical = 9.dp)
            .testTag("global-banner-alert"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            if (banner.kind == AlertKind.Error) {
                ResultFaceBadge(
                    success = false,
                    size = 18.dp,
                    tint = accent,
                    fillColor = accent.copy(alpha = 0.14f),
                    animKey = banner.detail,
                )
            } else {
                Box(Modifier.size(8.dp).clip(CircleShape).background(accent))
            }
            Text(banner.title, style = MikaType.Caption.copy(fontWeight = FontWeight.SemiBold), color = c.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Text(
                "关闭",
                Modifier.clip(RoundedCornerShape(10.dp)).clickable { onDismiss() }.padding(horizontal = 6.dp, vertical = 2.dp),
                style = MikaType.Caption,
                color = c.ink3,
            )
        }
        Text(banner.detail, style = MikaType.Caption, color = c.ink2, maxLines = 2, overflow = TextOverflow.Ellipsis)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (banner.kind == AlertKind.ConfirmationNeeded && banner.confirmationKey != null) {
                BannerActionChip("允许", c.accent, c.accentSoft, Modifier.testTag("global-banner-confirm-approve")) {
                    onApproveConfirmation(banner.confirmationKey)
                }
                BannerActionChip("拒绝", c.bad, c.bad.copy(alpha = 0.14f), Modifier.testTag("global-banner-confirm-decline")) {
                    onDeclineConfirmation(banner.confirmationKey)
                }
            }
            if (banner.kind == AlertKind.Paused) {
                BannerActionChip("我处理好了 · 继续", Color.White, c.accent, Modifier.testTag("global-banner-resume")) {
                    onResume(banner.conversationId)
                }
                BannerActionChip("中止", c.bad, c.bad.copy(alpha = 0.14f), Modifier.testTag("global-banner-alert-stop")) {
                    onStop()
                }
            }
            if (banner.kind == AlertKind.VirtualDisplayBlank) {
                BannerActionChip("切到主屏继续", c.accent, c.accentSoft) {
                    onSwitchToMainScreen(banner.retryGoal, banner.conversationId)
                }
            }
            if (banner.kind == AlertKind.TakeoverNeeded) {
                BannerActionChip("立即接管", Color.White, accent, Modifier.testTag("global-banner-takeover-start")) {
                    onTakeover()
                }
                BannerActionChip("中止", c.bad, c.bad.copy(alpha = 0.14f), Modifier.testTag("global-banner-alert-stop")) {
                    onStop()
                }
            }
            if (banner.kind == AlertKind.Error && !banner.retryGoal.isNullOrBlank()) {
                BannerActionChip("重试", c.accent, c.accentSoft) {
                    onRetry(banner.retryGoal, banner.conversationId)
                }
            }
            BannerActionChip("打开 Aura", c.ink2, c.fill) {
                onOpen(banner.conversationId)
            }
        }
    }
}

@Composable
private fun BannerActionChip(label: String, textColor: Color, bg: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(label, style = MikaType.Caption.copy(fontWeight = FontWeight.SemiBold), color = textColor)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VirtualDisplayMiniPreview(
    frame: Bitmap?,
    pipInput: PipInput?,
    touchEnabled: Boolean,
    onSwitchToMainScreen: () -> Unit,
    onOpenAura: () -> Unit,
    onCollapse: () -> Unit,
) {
    val c = MikaTheme.colors
    val scope = rememberCoroutineScope()
    var enlarged by remember { mutableStateOf(false) }
    val previewWidth = if (enlarged) 210.dp else 134.dp
    val validFrame = frame?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
    val aspect = validFrame?.let { (it.width.toFloat() / it.height.toFloat()).coerceIn(0.35f, 2.2f) } ?: (9f / 20f)
    val previewShape = RoundedCornerShape(14.dp)

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(c.fill.copy(alpha = 0.88f))
            .padding(8.dp)
            .testTag("global-banner-virtual-preview"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier
                .width(previewWidth)
                .aspectRatio(aspect)
                .clip(previewShape)
                .background(c.surface)
                .border(1.dp, c.accent.copy(alpha = 0.35f), previewShape)
                .then(
                    if (touchEnabled && pipInput != null) {
                        islandPreviewTouchModifier(pipInput, scope)
                    } else {
                        Modifier
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (validFrame != null) {
                val img = remember(validFrame) { validFrame.asImageBitmap() }
                Image(
                    bitmap = img,
                    contentDescription = "副屏实时画面",
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit,
                )
                TouchRippleLayer(
                    filterDisplayId = { it != Display.DEFAULT_DISPLAY },
                    minRadiusDp = 3f,
                    maxRadiusDp = 16f,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Text("等待副屏画面…", style = MikaType.Caption, color = c.ink3)
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            BannerActionChip(if (enlarged) "缩小" else "放大", c.ink, c.surface) {
                enlarged = !enlarged
            }
            BannerActionChip("切主屏", c.accent, c.accentSoft) {
                onCollapse()
                onSwitchToMainScreen()
            }
            BannerActionChip("进 Aura", c.ink, c.surface) {
                onCollapse()
                onOpenAura()
            }
            BannerActionChip("收起", c.ink3, c.surface) {
                onCollapse()
            }
        }
    }
}

private fun islandPreviewTouchModifier(input: PipInput, scope: CoroutineScope): Modifier = Modifier.pointerInput(input) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        down.consume()
        val points = mutableListOf(down.position)
        var lastUptime = down.uptimeMillis
        var moved = false
        while (true) {
            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
            if (!change.pressed) break
            change.consume()
            points += change.position
            lastUptime = change.uptimeMillis
            if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) moved = true
        }
        val pts = points.map { p ->
            (p.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f) to
                (p.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
        }
        if (!moved) {
            val (fx, fy) = pts.last()
            scope.launch { input.tap(fx, fy) }
        } else {
            val duration = (lastUptime - down.uptimeMillis).coerceIn(80L, 600L)
            scope.launch { input.swipe(pts, duration) }
        }
    }
}
