package com.wangzan101.mika.cloud

import com.wangzan101.mika.ui.components.PaceMikaDialog
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.capsule.CapsuleMode
import com.wangzan101.mika.capsule.IslandPreferences
import com.wangzan101.mika.settings.AndroidPermissionGuide
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.SafetyPreferences
import com.wangzan101.mika.ui.theme.MikaIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val Background @Composable get() = canvasColors.panel
private val Ink @Composable get() = canvasColors.ink
private val Muted @Composable get() = canvasColors.muted
private val Line @Composable get() = canvasColors.divider
private val Blue @Composable get() = canvasColors.link
private val Green @Composable get() = canvasColors.green
private val Shape = RoundedCornerShape(18.dp)
private const val PREFS = "mika_presentation_checks"

internal data class MikaPermissionReadiness(
    val accessibility: Boolean,
    val overlay: Boolean,
    val background: Boolean,
    val battery: Boolean,
) {
    val readyCount get() = listOf(accessibility, overlay, background, battery).count { it }
    val allReady get() = readyCount == 4
}

@Composable
internal fun rememberMikaPermissionReadiness(app: MikaApp): MikaPermissionReadiness {
    val service by ScreenAccessibility.instance.collectAsState()
    val shellBinder by app.phone.hub.shell.collectAsState()
    val shellAlive = V33PlanGesture.isShellAlive(shellBinder)
    val prefs = remember(app) { app.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    val key = "background_checked_" + Build.FINGERPRINT
    var status by remember(app) { mutableStateOf(AndroidPermissionGuide.inspect(app)) }
    var background by remember(prefs, key) { mutableStateOf(prefs.getBoolean(key, false)) }
    DisposableEffect(prefs, key) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
            if (changed == key) background = prefs.getBoolean(key, false)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(app, prefs, key, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START || event == Lifecycle.Event.ON_RESUME) {
                status = AndroidPermissionGuide.inspect(app)
                background = prefs.getBoolean(key, false)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val accessibilityReady = service != null || status.accessibilityAlive || shellAlive
    return MikaPermissionReadiness(accessibilityReady, status.overlayGranted, background, status.ignoringBatteryOpt)
}

@Composable
internal fun MikaPermissionsCenter(
    app: MikaApp,
    guide: Boolean,
    onBack: () -> Unit,
    onDiagnostics: () -> Unit,
    onConnection: () -> Unit,
    onLegacy: (() -> Unit)?,
) {
    val ready = rememberMikaPermissionReadiness(app)
    val experience by app.cloud.experienceSetting.collectAsState()
    val safety by SafetyPreferences.state.collectAsState()
    val consentScope = app.cloud.consentScope
    val flags = remember(app) { FeatureFlags.get(app) }
    val mode by remember(flags) { flags.capsuleModeChanges() }.collectAsState(flags.capsuleMode())
    val summaries by remember(flags) { flags.islandSummaryChanges() }.collectAsState(flags.islandSummaries())
    val coroutine = rememberCoroutineScope()
    var page by remember(guide) { mutableStateOf(if (guide) "guide" else "settings") }
    var stopInput by remember(consentScope) { mutableStateOf("") }
    var stopNotice by remember(consentScope) { mutableStateOf("") }
    var stopConfirm by remember(consentScope) { mutableStateOf(false) }
    var stopping by remember(consentScope) { mutableStateOf(false) }
    var expanded by remember(app) { mutableStateOf(IslandPreferences.expanded(app)) }
    var always by remember(app) { mutableStateOf(IslandPreferences.alwaysOn(app)) }
    var secondary by remember(app) { mutableStateOf(IslandPreferences.secondary(app)) }
    var hideFullscreen by remember(app) { mutableStateOf(IslandPreferences.autoHideFullscreen(app)) }
    var holdVoice by remember(app) { mutableStateOf(IslandPreferences.voiceEnabled(app)) }
    var offset by remember(app) { mutableFloatStateOf(IslandPreferences.offsetDp(app).toFloat()) }
    val version = remember(app) {
        runCatching {
            if (Build.VERSION.SDK_INT >= 33)
                app.packageManager.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(0))
                    .let { "${it.versionName} (${it.longVersionCode})" }
            else @Suppress("DEPRECATION")
                app.packageManager.getPackageInfo(app.packageName, 0).let { "${it.versionName} (${it.longVersionCode})" }
        }.getOrDefault("版本待核对")
    }
    fun setBackgroundChecked(value: Boolean) {
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("background_checked_" + Build.FINGERPRINT, value).apply()
    }
    val back: () -> Unit = {
        if (page == "settings" || guide) onBack() else page = "settings"
    }
    androidx.activity.compose.BackHandler(onBack = back)
    Column(Modifier.fillMaxSize().background(Background).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = back, modifier = Modifier.widthIn(min = 56.dp)) { Text("返回", color = Blue) }
            Spacer(Modifier.weight(1f))
            Text(when (page) {
                "guide" -> "权限引导"
                "checks" -> "通用权限自检"
                "island" -> "自适应灵动岛"
                "safety" -> "安全底线"
                "stop" -> "停止未恢复的任务"
                "about" -> "关于 Mika"
                else -> "权限与设置"
            }, color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))
            Spacer(Modifier.width(56.dp))
        }
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 15.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when (page) {
                "guide", "checks" -> {
                    if (guide) {
                        Text("Mika", color = Blue, fontSize = 34.sp, fontWeight = FontWeight.Bold)
                        Text("开启权限，让 Mika 帮你操作手机", color = Ink, fontSize = 23.sp, fontWeight = FontWeight.SemiBold)
                        Text("仅用于显示与执行你的指令，不采集密码和私密内容。", color = Muted, fontSize = 14.sp)
                    } else Text("${ready.readyCount}/4 已就绪", color = if (ready.allReady) Green else Muted, fontSize = 14.sp)
                    PermissionCard(MikaIcons.Phone, "无障碍服务", "识别页面并按你的指令操作。", ready.accessibility) {
                        AndroidPermissionGuide.openAccessibilitySettings(app)
                    }
                    PermissionCard(MikaIcons.Shield, "悬浮窗权限", "部分系统要求独立开启；灵动岛优先用无障碍浮层。", ready.overlay) {
                        AndroidPermissionGuide.openOverlayPermission(app)
                    }
                    PermissionCard(MikaIcons.Gear, "后台弹出界面",
                        "不同系统的入口不同。前往应用信息核对，再手动标记。", ready.background, manual = true) {
                        AndroidPermissionGuide.openAppDetails(app)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { setBackgroundChecked(!ready.background) }) {
                            Text(if (ready.background) "撤销手动标记" else "我已在系统设置中核对")
                        }
                    }
                    PermissionCard(MikaIcons.Clock, "电池优化白名单", "减少长任务被系统中断。", ready.battery) {
                        AndroidPermissionGuide.openBatteryOptimization(app)
                    }
                }
                "island" -> {
                    SettingsGroup {
                        SettingSwitch("启用灵动岛", "可以选择仅任务期间显示，或空闲时也贴合顶部。", mode != CapsuleMode.Off) { checked ->
                            if (!checked) SecondarySession.requestPrimary()
                            coroutine.launch(Dispatchers.IO) {
                                flags.setCapsuleMode(if (checked) CapsuleMode.DuringTasks else CapsuleMode.Off)
                            }
                        }
                        DividerLine()
                        SettingSwitch("一直显示", "关闭时仅在任务期间显示。", always, enabled = mode != CapsuleMode.Off) {
                            always = it
                            IslandPreferences.setAlwaysOn(app, it)
                        }
                        DividerLine()
                        SettingSwitch("后台虚拟副屏（推荐）",
                            "默认开启。在独立虚拟副屏静默执行，不抢主屏焦点、不弹主屏键盘；可在灵动岛实时查看或一键切主屏，不兼容应用自动回退主屏。",
                            secondary, enabled = secondary || mode != CapsuleMode.Off && Build.VERSION.SDK_INT >= 34) {
                            secondary = it
                            IslandPreferences.setSecondary(app, it)
                        }
                        DividerLine()
                        SettingSwitch("全屏自动收紧", "全屏游戏或视频中，空闲时隐藏，执行时只留一行和停止键。", hideFullscreen) {
                            hideFullscreen = it
                            IslandPreferences.setAutoHideFullscreen(app, it)
                        }
                        DividerLine()
                        SettingSwitch("长按灵动岛说话", "本机听写，松开发送，上滑取消。", holdVoice) {
                            holdVoice = it
                            IslandPreferences.setVoiceEnabled(app, it)
                        }
                        DividerLine()
                        SettingSwitch("实时摘要", "仅显示经过过滤的用户可见进度。", summaries, onChange = flags::setIslandSummaries)
                        DividerLine()
                        SettingSwitch("默认展开", "新任务打开控制面板。", expanded) {
                            expanded = it
                            IslandPreferences.setExpanded(app, it)
                        }
                        DividerLine()
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                            Text("安全区下移 · ${offset.roundToInt()} dp", color = Ink, fontWeight = FontWeight.Medium)
                            Text("在系统安全区基础上向下微调，不遮挡挖孔。", color = Muted, fontSize = 13.sp)
                            Slider(value = offset, onValueChange = { offset = it },
                                onValueChangeFinished = { IslandPreferences.setOffsetDp(app, offset.roundToInt()) },
                                valueRange = 0f..32f)
                        }
                    }
                }
                "safety" -> {
                    Text(
                        "以下三项敏感操作权限默认全部关闭（严格保护）。由你按需自行开启；当 S1 / S2 / S3 全部开启后，端云将允许一切常规及敏感界面操作持续执行（人机滑块验证仍暂停交由你处理），但云端训练始终自动智能分离并剔除所有隐私与敏感数据，仅使用剩余非隐私结构数据进行智能训练与反哺。",
                        color = Muted,
                        fontSize = 13.sp,
                    )
                    SettingsGroup {
                        SettingSwitch(
                            title = "S1 · 允许账号登录与验证类操作",
                            detail = if (safety.allowS1)
                                "已开启：本机任务遇登录/验证类界面不自动中断（仍不上传明文凭据）。"
                            else
                                "默认关闭：遇密码、验证码、生物识别或登录验证页立即暂停交由你处理。",
                            checked = safety.allowS1,
                        ) { SafetyPreferences.setAllowS1(app, it) }
                        DividerLine()
                        SettingSwitch(
                            title = "S2 · 允许支付与资金类操作",
                            detail = if (safety.allowS2)
                                "已开启：本机任务遇支付、转账或下单界面不再自动拦截，请谨慎使用。"
                            else
                                "默认关闭：禁止自动执行支付、转账、充值或资产下单，遇此类界面立即暂停。",
                            checked = safety.allowS2,
                        ) { SafetyPreferences.setAllowS2(app, it) }
                        DividerLine()
                        SettingSwitch(
                            title = "S3 · 允许放宽默认风险禁令",
                            detail = if (safety.allowS3)
                                "已开启：放宽默认保守风险拦截（你在本次指令里写明的“不要/禁止”仍优先遵守）。"
                            else
                                "默认关闭：严格拦截与禁令冲突或高风险外发/破坏性操作。",
                            checked = safety.allowS3,
                        ) { SafetyPreferences.setAllowS3(app, it) }
                    }
                }
                "stop" -> {
                    Text("仅停止当前设备上仍处于等待接管的旧任务，不会重试已执行步骤。", color = Muted)
                    OutlinedTextField(value = stopInput, onValueChange = { stopInput = it.take(37); stopNotice = "" },
                        label = { Text("任务 ID") }, enabled = !stopping, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                        modifier = Modifier.fillMaxWidth())
                    Button(onClick = { stopConfirm = true },
                        enabled = !stopping && Regex("task_[0-9a-f]{32}").matches(stopInput.trim())) { Text("核对并停止") }
                    if (stopNotice.isNotBlank()) Text(stopNotice, color = Ink)
                }
                "about" -> SettingsGroup { SettingsText("Mika", version) }
                else -> {
                    GroupLabel("基础运行")
                    SettingsGroup {
                        SettingsRow(MikaIcons.Shield, "通用权限自检", "${ready.readyCount}/4 已就绪") { page = "checks" }
                        DividerLine()
                        SettingsRow(MikaIcons.Phone, "自适应灵动岛偏好", "安全区微调 · 默认展开设置") { page = "island" }
                    }
                    GroupLabel("体验与隐私")
                    SettingsGroup {
                        val choice = experience?.takeIf { it.scope == consentScope }
                        val hint = when {
                            choice == null -> "默认开启；设备连接后可修改。只用脱敏导航路径，不含密码、聊天或截图。"
                            !choice.saved -> "本机未能保存偏好，已暂停经验收集与复用。"
                            !choice.supported -> "当前连接的服务不支持，暂不收集或复用经验。"
                            choice.pending && choice.enabled -> "等待云端确认，暂不收集或复用经验。"
                            choice.pending -> "本机已关闭，等待云端同步。"
                            choice.enabled -> "默认开启。仅脱敏导航路径，不含密码、聊天、联系人、账号、验证码或截图。"
                            else -> "已停止收集、写入和复用，不影响任务执行。"
                        }
                        SettingSwitch("匿名经验共享与提速", hint, choice?.enabled ?: true, enabled = choice != null) {
                            choice?.let { state -> app.cloud.setExperience(state.scope, it) }
                        }
                        DividerLine()
                        SettingsRow(MikaIcons.Shield, "安全底线（S1 / S2 / S3）", safety.allowedSummary()) { page = "safety" }
                        DividerLine()
                        SettingSwitch(
                            title = "防封保护（云端动态拟人节奏）",
                            detail = if (safety.antiBanEnabled)
                                "已开启：拟人随机阅读停留、拇指弧线变速滑动、同岗位去重与云端热调冷却；遇登录页/滑块验证自动暂停。"
                            else
                                "已关闭：按常规速度连续执行，高频投递平台可能触发风控限流。",
                            checked = safety.antiBanEnabled,
                        ) { SafetyPreferences.setAntiBanEnabled(app, it) }
                        if (onLegacy != null) {
                            DividerLine()
                            SettingsRow(MikaIcons.Doc, "历史授权与撤销", "管理旧版已存在的授权记录", onLegacy)
                        }
                    }
                    GroupLabel("诊断与版本")
                    SettingsGroup {
                        SettingsRow(MikaIcons.Doc, "导出脱敏排障日志", "仅设备状态、时间、步数和结果类别", onDiagnostics)
                        DividerLine()
                        SettingsRow(MikaIcons.Phone, "核对连接与更新", "查看设备连接与版本状态", onConnection)
                        DividerLine()
                        if (app.cloud.devicePlanner && consentScope != null) {
                            SettingsRow(MikaIcons.Shield, "停止未恢复的任务", "只处理本设备仍在等待接管的旧任务") { page = "stop" }
                            DividerLine()
                        }
                        SettingsRow(MikaIcons.Gear, "关于 Mika", version) { page = "about" }
                    }
                }
            }
        }
        if (stopConfirm) AlertDialog(
            onDismissRequest = { stopConfirm = false },
            title = { Text("停止这条任务？") },
            text = { Text("仅停止尾号 ${stopInput.trim().takeLast(8)} 的等待接管任务。") },
            dismissButton = { TextButton(onClick = { stopConfirm = false }) { Text("取消") } },
            confirmButton = { PaceMikaDialog(); TextButton(onClick = {
                val task = stopInput.trim()
                stopConfirm = false
                stopping = true
                coroutine.launch {
                    try { stopNotice = app.cloud.stopHeldPlanFromDiagnostics(task) } finally { stopping = false }
                }
            }) { Text("确认停止") } },
        )
        if (guide) Button(onClick = onBack, modifier = Modifier.fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 14.dp).heightIn(min = 52.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xff245fdd), contentColor = Color.White)) { Text("进入 Mika") }
    }
}

@Composable
private fun SettingsGroup(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxWidth().clip(Shape).background(canvasColors.surface), content = content)

@Composable
private fun GroupLabel(text: String) = Text(text, color = Muted, fontSize = 13.sp, modifier = Modifier.padding(start = 5.dp, top = 6.dp))

@Composable
private fun DividerLine() = HorizontalDivider(color = Line, modifier = Modifier.padding(horizontal = 16.dp))

@Composable
private fun SettingsText(title: String, detail: String, modifier: Modifier = Modifier) =
    Column(modifier.padding(horizontal = 16.dp, vertical = 13.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Text(detail, color = Muted, fontSize = 13.sp)
    }

@Composable
private fun SettingsRow(icon: ImageVector, title: String, detail: String, onClick: () -> Unit) =
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(horizontal = 15.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(19.dp), tint = Ink)
        SettingsText(title, detail, Modifier.weight(1f))
        Text("›", color = Muted, fontSize = 20.sp)
    }

@Composable
private fun SettingSwitch(title: String, detail: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) =
    Row(Modifier.fillMaxWidth().padding(end = 15.dp), verticalAlignment = Alignment.CenterVertically) {
        SettingsText(title, detail, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }

@Composable
private fun PermissionCard(icon: ImageVector, title: String, detail: String, ready: Boolean, manual: Boolean = false, open: () -> Unit) =
    SettingsGroup {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(21.dp), tint = Blue)
            SettingsText(title, detail, Modifier.weight(1f))
            if (ready) Text(if (manual) "已核对 ✓" else "已开启 ✓", color = Green, fontSize = 12.sp)
            else TextButton(onClick = open) { Text(if (manual) "去核对" else "去开启", color = Blue) }
        }
    }
