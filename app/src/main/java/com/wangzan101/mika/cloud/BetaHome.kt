package com.wangzan101.mika.cloud

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.wangzan101.mika.BuildConfig
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.about.ApkIntegrity
import com.wangzan101.mika.about.ReleaseInfo
import com.wangzan101.mika.about.ui.UpdateDownloadControls
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.core.cloud.CloudOta
import com.wangzan101.mika.settings.BatteryOptimizationGuide
import com.wangzan101.mika.settings.OriginOsKeepAliveGuide
import com.wangzan101.mika.task.TaskService
import com.wangzan101.mika.ui.components.PageBackground
import kotlinx.coroutines.launch

@Composable
internal fun BetaHomeGate(content: @Composable () -> Unit) {
    val app = LocalContext.current.applicationContext as MikaApp
    val state by app.cloud.state.collectAsState()
    if (state.debugDirect && !state.ota.requiresUpgrade()) content() else BetaHome()
}

@Composable
internal fun BetaHome(startInSettings: Boolean = false, onBack: (() -> Unit)? = null) {
    val context = LocalContext.current
    val app = context.applicationContext as MikaApp
    val cloud = app.cloud
    val state by cloud.state.collectAsState()
    val task by app.taskState.state.collectAsState()
    val activeTask by app.taskState.busy.collectAsState()
    val accessibility by ScreenAccessibility.instance.collectAsState()
    var settings by rememberSaveable { mutableStateOf(startInSettings) }
    var invite by remember { mutableStateOf("") }
    var input by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun submit(action: suspend () -> Unit) {
        if (pending) return
        pending = true
        scope.launch {
            try { action() } finally { pending = false }
        }
    }
    fun back() { if (onBack != null) onBack() else settings = false }

    val forced = state.ota.requiresUpgrade()
    BackHandler(enabled = settings && !forced, onBack = ::back)
    PageBackground(Modifier.fillMaxSize()) {
        Column(
            Modifier.statusBarsPadding().navigationBarsPadding().imePadding().fillMaxSize()
                .verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                Text(if (settings && !forced) "接入设置" else "Mika · 暂时免费", style = MaterialTheme.typography.headlineSmall)
                if (!forced) {
                    TextButton(onClick = { if (settings) back() else settings = true }) {
                        Text(if (settings) "返回" else "设置")
                    }
                }
            }
            if (forced || settings) {
                BetaUpdateCard(ota = state.ota, forced = forced, checking = pending,
                    onRefresh = { submit { cloud.refresh() } })
            }
            if (!forced && settings) {
                BetaPermissions(accessibility != null)
            }
            if (!forced && !settings) {
                if (state.ota?.versionCode?.let { it > BuildConfig.VERSION_CODE } == true) {
                    TextButton(onClick = { settings = true }) { Text("有可用更新") }
                }
                val device = state.device
                if (device == null) {
                    BetaCard("正在连接云端") {
                        Text("暂时免费，需使用授权邀请码激活设备。")
                        OutlinedTextField(invite, { invite = it.take(96) }, Modifier.fillMaxWidth(),
                            label = { Text("授权邀请码") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                            visualTransformation = PasswordVisualTransformation())
                        Button(onClick = {
                            val code = invite.trim()
                            submit {
                                cloud.activate(code)
                                if (cloud.state.value.error == null) invite = ""
                            }
                        }, enabled = !pending && invite.isNotBlank()) { Text("激活设备") }
                        TextButton(onClick = { submit { cloud.refresh() } }, enabled = !pending) { Text("重新连接") }
                    }
                    BetaPermissions(accessibility != null)
                } else {
                    BetaCard("今日免费任务剩余 ${device.remaining} / ${device.quota}") {
                        when {
                            accessibility == null -> Text("先开启 Mika 无障碍服务，即可运行任务。")
                            state.workflows.isEmpty() -> Text("当前暂无可用工作流。")
                        }
                        for (workflow in state.workflows) {
                            val title = if (workflow.id == "system_device_info") "读取设备信息"
                                else workflow.id.replace('_', ' ')
                            TextButton(onClick = { selected = workflow.id }, enabled = !pending && !activeTask) {
                                Text(if (selected == workflow.id) "已选中 · $title" else title)
                            }
                        }
                        if (selected != null) {
                            OutlinedTextField(input, { input = it.take(MAX_TASK_INPUT) }, Modifier.fillMaxWidth(),
                                label = { Text("补充要求（可选）") }, maxLines = 3)
                            Button(onClick = {
                                val id = selected ?: return@Button
                                val details = input
                                submit { cloud.submit(id, details) }
                            }, enabled = accessibility != null && !activeTask && !pending && device.remaining > 0 &&
                                state.workflows.any { it.id == selected }) {
                                Text(if (pending) "正在提交" else "开始任务")
                            }
                        }
                        if (device.remaining <= 0) Text("今日免费额度已用完，明天会恢复。输入邀请码可以增加额度。")
                        OutlinedTextField(invite, { invite = it.take(96) }, Modifier.fillMaxWidth(),
                            label = { Text("邀请码（增加额度）") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                            visualTransformation = PasswordVisualTransformation())
                        Button(onClick = {
                            val code = invite.trim()
                            submit {
                                cloud.activate(code)
                                if (cloud.state.value.error == null) invite = ""
                            }
                        }, enabled = !pending && invite.isNotBlank()) {
                            Text(if (pending) "正在提交" else "增加额度")
                        }
                        TextButton(onClick = { submit { cloud.refresh() } }, enabled = !pending) { Text("刷新额度与工作流") }
                    }
                    BetaTaskStatus(task, activeTask)
                    if (accessibility == null) BetaPermissions(false)
                }
            }
            state.error?.let {
                Text(betaError(it), color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun BetaTaskStatus(task: TaskState, active: Boolean) {
    val context = LocalContext.current
    val app = context.applicationContext as MikaApp
    val runKey = app.taskState.shownRun?.key
    if (task == TaskState.Idle && !active) return
    BetaCard("任务进度") {
        when (task) {
            TaskState.Idle -> Text("正在启动任务")
            is TaskState.Running -> {
                Text(task.note.ifBlank { "正在执行" })
                if (runKey != null) TextButton(onClick = { app.cloud.requestTakeover() }) { Text("我来操作") }
            }
            is TaskState.Held -> {
                Text(task.reason.why.ifBlank { "任务已暂停" })
                if (task.reason.resumable && runKey != null) {
                    Button(onClick = {
                        (context as? Activity)?.moveTaskToBack(true)
                        TaskService.resume(context, runKey)
                    }) { Text("处理完毕，继续任务") }
                }
            }
            is TaskState.WaitingTakeover -> {
                Text(task.message)
                val takeoverStage by app.taskState.takeoverStage.collectAsState()
                if (runKey != null && takeoverStage == com.wangzan101.mika.takeover.Takeover.Stage.HandedOver) {
                    Button(onClick = { TaskService.handBack(context, runKey = runKey) }) { Text("处理完毕，继续任务") }
                } else if (runKey != null) {
                    Button(onClick = { TaskService.takeOver(context, runKey = runKey) }) { Text("接管任务") }
                }
            }
            is TaskState.WaitingInput -> {
                Text(task.prompt)
                var answer by remember(task) { mutableStateOf("") }
                OutlinedTextField(answer, { answer = it.take(MAX_TASK_INPUT) }, Modifier.fillMaxWidth(),
                    label = { Text("回复") }, singleLine = true)
                Button(onClick = { if (runKey != null) TaskService.answer(context, answer.trim(), runKey) },
                    enabled = runKey != null && answer.isNotBlank()) { Text("发送回复") }
            }
            is TaskState.WaitingConfirmation -> Text("正在等待本机确认。请通过系统通知或悬浮提示查看操作详情。")
            is TaskState.Succeeded -> Text(task.answer)
            is TaskState.Failed -> Text(task.reason)
            TaskState.Cancelled -> Text("任务已取消")
        }
        if (active && runKey != null && task !is TaskState.Terminal) {
            TextButton(onClick = { TaskService.cancel(context, runKey) }) { Text("取消任务") }
        }
    }
}

@Composable
private fun BetaPermissions(accessibility: Boolean) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    fun notificationsEnabled() = context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true
    var notifications by remember { mutableStateOf(notificationsEnabled()) }
    var battery by remember { mutableStateOf(BatteryOptimizationGuide.isIgnoringBatteryOptimizations(context)) }
    var notificationsRequested by rememberSaveable { mutableStateOf(false) }
    val requestNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notifications = notificationsEnabled()
    }
    DisposableEffect(context, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notifications = notificationsEnabled()
                battery = BatteryOptimizationGuide.isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    BetaCard("设备权限") {
        PermissionRow("无障碍服务", accessibility) { OriginOsKeepAliveGuide.openAccessibilitySettings(context) }
        PermissionRow("任务通知", notifications) {
            if (Build.VERSION.SDK_INT >= 33 && !notificationsRequested &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                notificationsRequested = true
                requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                openSettings(context, Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            }
        }
        PermissionRow("忽略电池优化", battery) { OriginOsKeepAliveGuide.openBatteryOptimization(context) }
        oemBackgroundTip()?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun PermissionRow(label: String, granted: Boolean, open: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label)
        if (granted) Text("已开启", color = MaterialTheme.colorScheme.primary)
        else TextButton(onClick = open) { Text("去设置") }
    }
}

private fun oemBackgroundTip(): String? {
    val vendor = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase()
    return when {
        "vivo" in vendor || "iqoo" in vendor ->
            "OriginOS：在电池设置里为 Mika 允许后台高耗电。长任务可以在最近任务里锁定 Mika。"
        "xiaomi" in vendor || "redmi" in vendor || "poco" in vendor ->
            "HyperOS：将 Mika 的省电策略设为「无限制」，并允许后台自启动。"
        "oppo" in vendor || "oneplus" in vendor || "realme" in vendor ->
            "ColorOS：在应用电池管理中允许 Mika 在后台运行，并检查自启动设置。"
        "huawei" in vendor || "honor" in vendor ->
            "HarmonyOS：在应用启动管理中为 Mika 允许自启动和后台活动。"
        else -> null
    }
}

private fun openSettings(context: Context, intent: Intent) {
    if (runCatching { context.startActivity(intent) }.isFailure) OriginOsKeepAliveGuide.openAppDetails(context)
}

@Composable
private fun BetaUpdateCard(ota: CloudOta?, forced: Boolean, checking: Boolean, onRefresh: () -> Unit) {
    val release = remember(ota) { ota?.asBetaRelease() }
    BetaCard(if (forced) "升级后继续使用" else "应用更新") {
        Text("当前版本 ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）")
        when {
            ota == null -> Text("尚未获取到公测版本信息。")
            ota.versionCode <= BuildConfig.VERSION_CODE && !forced -> Text("已是当前公测版本")
            release == null -> Text("更新包信息不完整，请刷新后重试。")
            else -> {
                Text("可更新到 ${ota.versionName}（${ota.versionCode}）")
                if (ota.notes.isNotBlank()) Text(ota.notes.take(900))
                UpdateDownloadControls(release)
            }
        }
        TextButton(onClick = onRefresh, enabled = !checking) { Text(if (checking) "正在检查" else "检查更新") }
    }
}

private fun CloudOta?.requiresUpgrade() = this?.minVersionCode?.let { it > BuildConfig.VERSION_CODE } == true

private fun CloudOta.asBetaRelease(): ReleaseInfo? {
    if (versionCode <= BuildConfig.VERSION_CODE || versionName.isBlank()) return null
    val release = ReleaseInfo(versionName, versionName, notes, null, CloudApi.DEFAULT_BASE, apkUrl,
        apkSize = size, apkDigest = sha256?.let { "sha256:$it" }, apkListKnown = true,
        betaVersionCode = versionCode.toLong())
    return release.takeIf { runCatching { ApkIntegrity.requireBetaMetadata(it) }.isSuccess }
}

@Composable
private fun BetaCard(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

private fun betaError(code: String): String = when (code) {
    "DEVICE_BUSY" -> "此设备已有任务在执行或等候处理。"
    "DEVICE_NOT_READY" -> "请解锁设备并检查无障碍服务是否在线。"
    "QUOTA_EXCEEDED", "DAILY_QUOTA_EXHAUSTED" -> "今日免费额度已用完，明天会恢复。输入邀请码可以增加额度。"
    "INVITE_EXPIRED" -> "邀请码已过期。"
    "INVITE_INVALID", "INVALID_INVITE" -> "邀请码不可用，请核对后重试。"
    "DEVICE_NOT_ACTIVATED" -> "设备尚未连接云端，请稍后重试。"
    "INVITE_ALREADY_USED" -> "这个邀请码已经用过了。"
    "INVITE_UNAVAILABLE" -> "邀请码不可用或已过期。"
    else -> "请求失败（$code），请重试。"
}

private const val MAX_TASK_INPUT = 500
