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
import com.wangzan101.mika.task.ConfirmationNotifier
import com.wangzan101.mika.task.ConfirmationCopy
import com.wangzan101.mika.task.TaskService
import com.wangzan101.mika.ui.components.PageBackground
import kotlinx.coroutines.launch

/** Only a mandatory upgrade replaces the existing Mika pages. Device access is a settings page. */
@Composable
internal fun CloudUpdateGate(content: @Composable () -> Unit) {
    val app = LocalContext.current.applicationContext as MikaApp
    val state by app.cloud.state.collectAsState()
    if (state.ota.requiresUpgrade()) CloudAccessSettings(onBack = null) else content()
}

@Composable
internal fun CloudAccessSettings(onBack: (() -> Unit)?) {
    val app = LocalContext.current.applicationContext as MikaApp
    val cloud = app.cloud
    val state by cloud.state.collectAsState()
    val task by app.taskState.state.collectAsState()
    val activeTask by app.taskState.busy.collectAsState()
    val accessibility by ScreenAccessibility.instance.collectAsState()
    val forced = state.ota.requiresUpgrade()
    var invite by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun submit(action: suspend () -> Unit) {
        if (pending) return
        pending = true
        scope.launch { try { action() } finally { pending = false } }
    }

    if (onBack != null) BackHandler(enabled = !forced, onBack = onBack)
    PageBackground(Modifier.fillMaxSize()) {
        Column(
            Modifier.statusBarsPadding().navigationBarsPadding().imePadding().fillMaxSize()
                .verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                Text(if (forced) "需要更新" else "云端接入", style = MaterialTheme.typography.headlineSmall)
                if (!forced && onBack != null) TextButton(onClick = onBack) { Text("返回") }
            }
            if (!forced) {
                val device = state.device
                BetaCard(if (device == null) "激活设备" else "设备与额度") {
                    Text(if (device == null) "使用授权邀请码连接此设备。"
                        else "今日任务余额：${device.remaining} / ${device.quota}")
                    if (device != null && device.remaining <= 0)
                        Text("今日额度已用完，可等待次日恢复或使用邀请码增加额度。")
                    OutlinedTextField(invite, { invite = it.take(96) }, Modifier.fillMaxWidth(),
                        label = { Text(if (device == null) "授权邀请码" else "邀请码（增加额度）") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                        visualTransformation = PasswordVisualTransformation())
                    Button(onClick = {
                        val code = invite.trim()
                        submit {
                            cloud.activate(code)
                            if (cloud.state.value.error == null) invite = ""
                        }
                    }, enabled = !pending && invite.isNotBlank()) { Text(if (device == null) "激活设备" else "增加额度") }
                    TextButton(onClick = { submit { cloud.refresh() } }, enabled = !pending) {
                        Text(if (device == null) "重新连接" else "刷新额度")
                    }
                }
                BetaPermissions(accessibility != null)
                CloudTaskStatus(task, activeTask)
            }
            BetaUpdateCard(ota = state.ota, forced = forced, checking = pending,
                onRefresh = { submit { cloud.refresh() } })
            val error = if (state.stopStorageUnavailable) "E_STORAGE_UNAVAILABLE" else state.error
            error?.let { Text(cloudError(it), color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
internal fun CloudTaskStatus(task: TaskState, active: Boolean) {
    val context = LocalContext.current
    val app = context.applicationContext as MikaApp
    val shown = app.taskState.shownRun
    val runKey = shown?.key
    val scope = rememberCoroutineScope()
    var stopNotice by remember(runKey) { mutableStateOf<String?>(null) }
    if (task == TaskState.Idle && !active) return
    BetaCard("任务进度") {
        val stopping = shown != null && (shown.stopPressed || app.cloud.isRunStopRequested(shown.key))
        if (stopping && task !is TaskState.Terminal) {
            Text("已请求停止，正在等待本机执行结束。")
        } else when (task) {
            TaskState.Idle -> Text("正在启动任务")
            is TaskState.Running -> {
                Text(CloudDisplay.text(task.note, "正在执行"))
                if (runKey != null) TextButton(onClick = { app.cloud.requestTakeover() }) { Text("我来操作") }
            }
            is TaskState.Held -> {
                Text(CloudDisplay.text(task.reason.why, "任务已暂停，请检查当前页面。"))
                if (task.reason.resumable && runKey != null) {
                    val holdToken = app.cloud.heldToken(runKey, task)
                    Button(onClick = {
                        (context as? Activity)?.moveTaskToBack(true)
                        TaskService.resumeHeld(context, runKey, holdToken)
                    }) { Text("处理完毕，继续任务") }
                }
            }
            is TaskState.WaitingTakeover -> {
                Text(CloudDisplay.text(task.message, "需要你接管当前页面。"))
                val takeoverStage by app.taskState.takeoverStage.collectAsState()
                val waitKey = shown?.takeover?.waitKey
                if (runKey != null && waitKey != null && takeoverStage == com.wangzan101.mika.takeover.Takeover.Stage.HandedOver) {
                    Button(onClick = { TaskService.handBack(context, waitKey = waitKey, runKey = runKey) }) { Text("处理完毕，继续任务") }
                } else if (runKey != null && waitKey != null) {
                    Button(onClick = { TaskService.takeOver(context, waitKey = waitKey, runKey = runKey) }) { Text("接管任务") }
                }
            }
            is TaskState.WaitingInput -> {
                Text(CloudDisplay.text(task.prompt, "请补充本次任务所需的信息。"))
                var answer by remember(task) { mutableStateOf("") }
                OutlinedTextField(answer, { answer = it.take(MAX_TASK_INPUT) }, Modifier.fillMaxWidth(),
                    label = { Text("回复") }, singleLine = true)
                Button(onClick = { if (runKey != null) TaskService.answer(context, answer.trim(), runKey) },
                    enabled = runKey != null && answer.isNotBlank()) { Text("发送回复") }
            }
            is TaskState.WaitingConfirmation -> {
                val req = task.request
                val token = ConfirmationNotifier.requestKey(task)
                Text(ConfirmationCopy.title(req))
                Text(ConfirmationCopy.detail(req, ConfirmationNotifier.appLabel(context, req.app)))
                if (runKey != null) Row {
                    TextButton(onClick = { TaskService.decline(context, token, runKey) }) { Text("不允许") }
                    Button(onClick = {
                        // Moving our UI away is not approval: only the existing single-use, page-bound gate may act.
                        (context as? Activity)?.moveTaskToBack(true)
                        TaskService.approve(context, token, runKey)
                    }) { Text("仅此一次，继续") }
                }
            }
            is TaskState.Succeeded -> Text(CloudDisplay.text(task.answer, "任务已完成，结果见任务回执。"))
            is TaskState.Failed -> Text(CloudDisplay.text(task.reason, "本次任务未完成，请查看任务回执。"))
            TaskState.Cancelled -> Text(if (shown?.stoppedWithUnknownPluginEffects == true && shown.state.value == task)
                context.getString(com.wangzan101.mika.R.string.recovery_stopped_plugin)
                else "本次执行已取消，已交给系统的操作结果仍需核对。")
        }
        if (active && runKey != null && task !is TaskState.Terminal) {
            TextButton(onClick = {
                val taskId = app.cloud.taskIdForRun(runKey)
                if (taskId == null) TaskService.cancel(context, runKey)
                else {
                    val stop = app.cloud.stopTask(taskId, runKey)
                    stopNotice = STOP_REQUEST_IN_PROGRESS
                    scope.launch { stopNotice = stop.await().description() }
                }
            }) { Text("停止任务") }
            stopNotice?.let { Text(it) }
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
            ota == null -> Text("尚未获取到版本信息。")
            ota.versionCode <= BuildConfig.VERSION_CODE && !forced -> Text("已是最新版本")
            release == null -> Text("更新包信息不完整，请刷新后重试。")
            else -> {
                Text("可更新到 ${ota.versionName}（${ota.versionCode}）")
                if (ota.notes.isNotBlank()) Text(CloudDisplay.text(ota.notes.take(900), "有新版 Mika 可用。"))
                UpdateDownloadControls(release)
            }
        }
        TextButton(onClick = onRefresh, enabled = !checking) { Text(if (checking) "正在检查" else "检查更新") }
    }
}

internal fun CloudOta?.requiresUpgrade() = this?.minVersionCode?.let { it > BuildConfig.VERSION_CODE } == true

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

internal fun cloudError(code: String): String = when (code) {
    "PLAN_LOCAL_PRIVACY" -> "请移除账号、凭据或财产等敏感内容。本次要求未上传。"
    "PLAN_USE_HOME" -> "请在 Mika 首页直接提交本次要求。"
    "FOLLOW_UP_FENCED" -> "任务或设备状态已变，未继续处理之前的排队要求。请核对最新回执。"
    "E_STOP_IDENTITY_UNAVAILABLE" -> "本机无法验证已登记的停止凭据，不会降级领用任务。请核对设备绑定。"
    "E_STORAGE_UNAVAILABLE" -> "本机停止记录不可用，已阻止继续执行。请先核对云端回执和实际操作，不要重复提交。"
    "TASK_FENCED" -> "这项任务不能再次执行，请先核对原任务回执和实际结果。"
    "TEACHING_IN_PROGRESS" -> "当前正在教学，未提交新任务。"
    "MIKA_PAUSED" -> "Mika 已暂停，未提交新任务。"
    "NO_CLOUD_WORKFLOW", "GOAL_SCOPE_UNSUPPORTED" -> "当前不能安全执行这项需求，请具体说明要查询的应用和内容。"
    "SUBMIT_IN_PROGRESS" -> "已在提交，请勿重复操作。"
    "INVALID_GOAL" -> "请输入不超过 ${CloudApi.MAX_INTENT} 字的明确要求。"
    "RECEIPT_UNAVAILABLE" -> "提交后未取得有效回执，尚不能确认任务状态。"
    "TASK_NOT_ACTIVE" -> "任务已不在运行，请刷新回执。"
    "TASK_NOT_TERMINAL" -> "任务结束后才能评价结果。"
    "DEVICE_BUSY" -> "此设备已有任务在执行或等候处理。"
    "DEVICE_NOT_READY" -> "请解锁设备并检查无障碍服务是否在线。"
    "QUOTA_EXCEEDED", "DAILY_QUOTA_EXHAUSTED" -> "今日免费额度已用完，明天会恢复。输入邀请码可以增加额度。"
    "INVITE_EXPIRED" -> "邀请码已过期。"
    "INVITE_INVALID", "INVALID_INVITE" -> "邀请码不可用，请核对后重试。"
    "DEVICE_NOT_ACTIVATED" -> "设备尚未连接云端，请稍后重试。"
    "INVITE_ALREADY_USED" -> "这个邀请码已经用过了。"
    "INVITE_UNAVAILABLE" -> "邀请码不可用或已过期。"
    else -> "请求未完成，请重试或检查连接状态。"
}

private const val MAX_TASK_INPUT = 500
