package com.wangzan101.mika.settings.ui

import com.wangzan101.mika.R
import androidx.compose.ui.res.stringResource
import com.wangzan101.mika.ui.components.keepsKeyboard
import com.wangzan101.mika.about.Diagnostics
import com.wangzan101.mika.about.DiagnosticsCollector
import com.wangzan101.mika.about.setupInputs
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import com.wangzan101.mika.ui.components.MikaTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.wangzan101.mika.core.device.shell.BuiltinShellFailure
import com.wangzan101.mika.core.device.shell.BuiltinShellFix
import com.wangzan101.mika.core.device.shell.BuiltinShellStatus
import com.wangzan101.mika.core.device.shell.HelperRestart
import com.wangzan101.mika.core.device.shell.PairingCode
import com.wangzan101.mika.core.device.shell.PairingNotifyIssue
import com.wangzan101.mika.core.device.shell.PhoneSetupFlow
import com.wangzan101.mika.core.device.shell.SetupPhase
import com.wangzan101.mika.core.device.shell.SetupStep
import com.wangzan101.mika.core.device.shell.SetupView
import com.wangzan101.mika.core.device.shell.StepMark
import com.wangzan101.mika.settings.AccessibilityState
import com.wangzan101.mika.settings.SystemStatus
import com.wangzan101.mika.cap.phone.PhoneServices
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.cap.phone.setup.DeveloperOptionsProfile
import com.wangzan101.mika.cap.phone.setup.DeveloperOptionsProfiles
import com.wangzan101.mika.cap.phone.setup.AssistOutcome
import com.wangzan101.mika.cap.phone.setup.runAssistedDeveloperSetup
import com.wangzan101.mika.ui.components.PageBackground
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.TopBar
import com.wangzan101.mika.ui.components.PlainListTheme
import com.wangzan101.mika.ui.components.StateCard
import com.wangzan101.mika.ui.components.TileTone
import com.wangzan101.mika.ui.components.GroupLabel
import com.wangzan101.mika.ui.components.Hairline
import com.wangzan101.mika.ui.components.RowChevron
import com.wangzan101.mika.ui.components.BarIconButton
import com.wangzan101.mika.ui.components.ActionSheet
import com.wangzan101.mika.ui.components.SheetAction
import com.wangzan101.mika.ui.theme.MikaSize
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.cardSurface
import com.wangzan101.mika.ui.components.FooterNote
import com.wangzan101.mika.ui.components.ProgressDots
import com.wangzan101.mika.ui.theme.MikaType
import com.wangzan101.mika.ui.theme.MikaShapes
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.wangzan101.mika.settings.ui.models.refresh
import com.wangzan101.mika.setup.ui.Onboarding
import com.wangzan101.mika.setup.ui.OnboardingStep
import com.wangzan101.mika.ui.DiagnosticsSheet

/** 用户确认做好的几步,转屏、进后台后还在。 */
private val StepSetSaver = Saver<Set<SetupStep>, String>(
    save = { set -> set.joinToString(",") { it.name } },
    restore = { s -> s.split(',').mapNotNull { n -> SetupStep.entries.firstOrNull { it.name == n } }.toSet() },
)

/**
 * 「设置手机操作」引导页:接上实时状态。每一步按系统开关自动打勾,读不到或读不准时用户点「我已经打开了,下一步」;
 * 点清单里前面的某一步可以回去重做。停在配对一步时开始找配对窗口:无障碍开着就由 Mika 自己读配对码,否则发带输入框的通知。
 * 安卓 11 以上、Mika 认得这台手机的设置页时,多一层自动协助:无障碍挪到第一步,开了以后由 Mika 替用户点开开发者选项、
 * USB 调试和配对窗口。手动的按钮一直都在;自动操作中途没成,就退回原来的手动步骤并说一句。[repair] 是从设置页「重新配对」进来的。
 */
@Composable
fun PhoneSetupScreen(status: SystemStatus, repair: Boolean, onFix: (Fix) -> Unit, onboarding: Boolean = false, onClose: () -> Unit) {
    val context = LocalContext.current
    val phone = remember { PhoneServices.of(context) }
    val pairing = phone.pairing
    val discovery by phone.shellControl.pairingDiscovery.collectAsState()
    val scanning by phone.shellManager.scanningPorts.collectAsState()
    val shell = status.builtinShell
    var repairStarted by rememberSaveable { mutableStateOf(false) }
    if (repair && !repairStarted) {
        repairStarted = true
        if (status.helperRestart == HelperRestart.UsbCommand) phone.shellManager.switchToDirectWireless()
        pairing.startRepair()
    }
    val repairing by pairing.repairing.collectAsState()
    var confirmed by rememberSaveable(stateSaver = StepSetSaver) { mutableStateOf(emptySet<SetupStep>()) }
    var revisit by rememberSaveable { mutableStateOf<SetupStep?>(null) }
    var askedNotifications by rememberSaveable { mutableStateOf(false) }
    var accessibilitySkipped by rememberSaveable { mutableStateOf(false) }
    var accessibilityConfirmationPending by rememberSaveable {
        mutableStateOf(status.accessibility != AccessibilityState.On)
    }
    // 能自动协助时无障碍排第一步;定下来就不再改回去,免得清单中途换顺序
    var accessibilityFirst by rememberSaveable { mutableStateOf(false) }
    // 自动操作没成:这次引导剩下的都走手动
    var assistFailed by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(status.accessibility, accessibilityFirst) {
        if (status.accessibility == AccessibilityState.On && !accessibilityFirst) {
            accessibilityConfirmationPending = false
        }
    }

    var diagnosticsOpen by rememberSaveable { mutableStateOf(false) }
    var usbAsked by rememberSaveable { mutableStateOf(false) }
    var stalledMs by remember { mutableLongStateOf(0L) }

    val inputs = status.setupInputs(discovery, repairing, accessibilitySkipped, confirmed, revisit, stalledMs, usbAsked)
        .copy(accessibilityFirst = accessibilityFirst, accessibilityConfirmationPending = accessibilityFirst && accessibilityConfirmationPending)
    val confirmationPending = inputs.accessibilityConfirmationPending
    val view = PhoneSetupFlow.view(inputs)
    val navigationScope = rememberCoroutineScope()
    var navigation by remember { mutableStateOf<Job?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val activityState by lifecycle.currentStateFlow.collectAsState()
    val profileLookup = remember { CompletableDeferred<DeveloperOptionsProfile?>() }
    var developerProfile by remember { mutableStateOf<DeveloperOptionsProfile?>(null) }
    LaunchedEffect(Unit) {
        developerProfile = DeveloperOptionsProfiles.forDevice()
        profileLookup.complete(developerProfile)
        if (developerProfile != null && status.sdkInt >= Build.VERSION_CODES.R) accessibilityFirst = true
    }
    val assistAvailable = accessibilityFirst && developerProfile != null && !assistFailed
    val assistDeveloperOptions = assistAvailable && inputs.accessibility && !view.revisiting
    val assistPairing = assistDeveloperOptions &&
        (view.current == SetupStep.PairingCode || (view.current == SetupStep.WirelessDebugging &&
            PhoneSetupFlow.effectiveStatus(shell, repairing) == BuiltinShellStatus.NotPaired))

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { navigation?.cancel() }

    fun openAccessibility() {
        if (!accessibilityFirst) {
            onFix(Fix.OpenAccessibility)
            return
        }
        navigation?.cancel()
        accessibilityConfirmationPending = true
        pairing.end(keepRepairing = true)
        onFix(Fix.OpenAccessibility)
    }

    fun startAssistedSetup(service: ScreenAccessibility) {
        navigation?.cancel()
        navigation = navigationScope.launch {
            val profile = profileLookup.await() ?: return@launch
            if (lifecycle.currentState != Lifecycle.State.RESUMED) return@launch
            if (runAssistedDeveloperSetup(phone, context, service, profile) == AssistOutcome.Failed) assistFailed = true
        }
    }

    fun confirmAccessibility() {
        if (!confirmationPending || lifecycle.currentState != Lifecycle.State.RESUMED) return
        val service = ScreenAccessibility.instance.value ?: return
        accessibilityConfirmationPending = false
        revisit = null
        if (!view.revisiting && assistAvailable) startAssistedSetup(service)
    }

    fun openDeveloperSetting(manual: Fix) {
        val service = ScreenAccessibility.instance.value
        if (!assistDeveloperOptions || service == null) {
            onFix(manual)
            return
        }
        startAssistedSetup(service)
    }

    fun openPairing(assist: Boolean) {
        navigation?.cancel()
        val service = ScreenAccessibility.instance.value
        if (assist && service != null) {
            startAssistedSetup(service)
            return
        }
        pairing.begin()
        onFix(Fix.OpenWirelessDebugging)
    }
    // 停在同一处没有进展时计时,换了地方从头算;到了时限就不用再数
    val stallPoint = PhoneSetupFlow.stallPoint(view)
    LaunchedEffect(stallPoint) {
        stalledMs = 0L
        if (stallPoint == null) return@LaunchedEffect
        val start = SystemClock.elapsedRealtime()
        while (stalledMs < PhoneSetupFlow.STALL_MS) {
            delay(1_000L)
            stalledMs = SystemClock.elapsedRealtime() - start
        }
    }
    // 「改用电脑启动」出现过就留着,不因为又开始连接而收回
    LaunchedEffect(view.usbFallback) { if (view.usbFallback) usbAsked = true }
    // 其他开关检测到开启后可以回到原步骤；无障碍会等用户确认。
    val revisitDetected = revisit?.let { PhoneSetupFlow.detected(it, inputs) }
    var revisitSawOff by rememberSaveable(revisit) { mutableStateOf(false) }
    LaunchedEffect(revisit, revisitDetected) {
        if (revisitDetected == false) revisitSawOff = true
        else if (revisitDetected == true && revisitSawOff && !confirmationPending) revisit = null
    }
    // 开始连接或已经成功:以助手为准,不再停在回头的那一步
    LaunchedEffect(view.phase) { if (view.phase == SetupPhase.Working || view.phase == SetupPhase.Success) revisit = null }
    // 到了配对一步:开始找配对窗口;通知没允许就在这时请求(配对码要填在通知里)。
    // 「配对」通知被关掉要去系统设置里开,不自动跳过去,页面上给按钮
    LaunchedEffect(view.current) {
        if (!confirmationPending && view.current == SetupStep.PairingCode) pairing.begin()
    }
    // 停在配对一步时离开引导页,多半是自己切去系统设置打开配对窗口(不一定点「去无线调试」):从这时起再看 10 分钟,
    // 免得引导页放久了,读配对码、弹填码通知都已经停了
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (!confirmationPending && view.current == SetupStep.PairingCode) pairing.begin()
    }
    // 走到配对一步后无障碍被系统断开:不退回无障碍一步,
    // 和跳过一样留在配对一步、改说在通知里填;又连上了照样自己读
    LaunchedEffect(view.current) {
        if (view.current == SetupStep.PairingCode) accessibilitySkipped = true
    }
    val notificationsOff = view.notifyIssue == PairingNotifyIssue.NotificationsOff
    LaunchedEffect(notificationsOff, activityState) {
        if (!confirmationPending && notificationsOff && !askedNotifications &&
            activityState == Lifecycle.State.RESUMED && navigation?.isActive != true
        ) {
            askedNotifications = true
            onFix(Fix.AllowNotifications)
        }
    }
    LaunchedEffect(view.phase) { if (view.phase == SetupPhase.Success) phone.setupPrompt.clear() }
    // 打开引导页时把「用电脑启动」的脚本备好(助手不在时带新口令)
    LaunchedEffect(Unit) { phone.shellManager.usbScript.refresh() }
    val usbCommand = remember { phone.shellManager.usbScript.command() }

    val copyUsbCommand = {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(PhoneSetupCopy.USB_TITLE, usbCommand))
        Toast.makeText(context, PhoneSetupCopy.USB_COPIED, Toast.LENGTH_SHORT).show()
    }
    // 没配好就不设置了:撤掉配对通知、不再找配对窗口(填码通知一到配对一步就放进通知栏,不撤会挂着;end 也结束重新配对)。
    // 正在配对、连接时让它做完,配好了留着「配对成功」
    val close = {
        navigation?.cancel()
        if (view.phase == SetupPhase.Guide || view.phase == SetupPhase.Failed) pairing.end() else pairing.cancelRepair()
        onClose()
    }
    BackHandler(onBack = close)
    PhoneSetupContent(
        view = view,
        onStepAction = { step ->
            when (step) {
                SetupStep.DeveloperOptions -> openDeveloperSetting(Fix.OpenAboutPhone)
                SetupStep.UsbDebugging -> openDeveloperSetting(Fix.OpenUsbDebugging)
                SetupStep.Accessibility -> openAccessibility()
                SetupStep.WirelessDebugging -> if (assistPairing) openPairing(true) else onFix(Fix.OpenDeveloperOptions)
                SetupStep.PairingCode -> openPairing(assistPairing)
                SetupStep.Connect -> Unit
            }
        },
        onFailureFix = { fix ->
            when (fix) {
                BuiltinShellFix.Retry -> onFix(Fix.RetryPhoneHelper)
                BuiltinShellFix.RePair -> openPairing(assistPairing)
                BuiltinShellFix.OpenWifi -> onFix(Fix.OpenWifi)
                BuiltinShellFix.OpenWirelessDebugging -> onFix(Fix.OpenWirelessDebugging)
                BuiltinShellFix.RunUsbCommand -> copyUsbCommand()
            }
        },
        onAllowNotifications = { onFix(Fix.AllowNotifications) },
        onOpenPairingChannel = { onFix(Fix.OpenPairingChannel) },
        headsUpLowered = status.notificationsAllowed && (status.attentionLowered || status.resultLowered),
        onOpenHeadsUp = { onFix(if (status.attentionLowered) Fix.OpenAttentionChannel else Fix.OpenResultChannel) },
        onConfirmStep = { step ->
            if (step == SetupStep.Accessibility) confirmAccessibility()
            else { confirmed = confirmed + step; revisit = null }
        },
        onSubmit = { code, port -> pairing.submit(code, port) },
        onClose = close,
        onAppInfo = { onFix(Fix.OpenAppInfo) },
        onSkipAccessibility = { accessibilityConfirmationPending = false; accessibilitySkipped = true; revisit = null },
        onRevisit = { step -> revisit = step },
        onboarding = onboarding,
        onDiagnostics = { diagnosticsOpen = true },
        scanning = scanning,
        onConnectPort = { port ->
            phone.pairing.scope.launch {
                phone.sharedShell.reconnect()
                phone.shellManager.connectWithPort(port)
            }
        },
        usbCommand = usbCommand,
        onAskUsb = { usbAsked = true },
        onCopyUsbCommand = copyUsbCommand,
        onSwitchToWireless = {
            phone.shellManager.switchToDirectWireless()
            pairing.startRepair()
            openPairing(assistDeveloperOptions)
        },
        assistPairing = assistPairing,
        assistAccessibility = accessibilityFirst && !view.revisiting,
        assistDeveloperOptions = assistDeveloperOptions,
        onManualDeveloperOptions = { onFix(Fix.OpenAboutPhone) },
        assistFailed = assistFailed,
    )
    // 卡在哪一步都能把诊断信息发给作者:用的是引导页此刻的输入,用户确认过的步骤也在里面
    if (diagnosticsOpen) {
        DiagnosticsSheet(load = { Diagnostics.render(DiagnosticsCollector.collect(context, status, inputs)) }, onDismiss = { diagnosticsOpen = false })
    }
}

/**
 * 不带状态的引导页,便于测试。和设置页一样是简约列表:一张步骤清单,做完的打勾写「已打开」,当前一步展开,后面的变灰。
 * 当前一步只有一句说明、一个主按钮和几条文字链接;少见的情况收进「遇到问题?」。
 * 读开关的几步都有 [onConfirmStep](「已打开,下一步」);做完的步骤带箭头可以点,[onRevisit] 回去重做,传 null 是回到原来的步骤。
 * [onboarding] 为真时是首次上手的最后一步,底部多一排分页点。[onSubmit] 收到的码已经校验过是 6 位数字。
 * 配对一步通知发不出来时([SetupView.needsNotifications]),先修通知是主按钮:[onAllowNotifications] 或 [onOpenPairingChannel]。
 * [onDiagnostics] 不为空时顶栏右边有「…」,里面是「复制诊断信息」;失败时出错的那一步里也有一条链接。
 * 除了成功,哪个阶段底部都有「稍后再说」,返回也总能离开:不把用户困在这一页。
 * [scanning] 为真时连接一步说明正在本机找端口;连不上时 [onConnectPort] 收用户填的无线调试端口(已校验 1–65535)。
 * [usbCommand] 不为空时才有「改用电脑启动」:平时不出现,只在无线调试一步有一条「找不到无线调试?」([onAskUsb]);
 * [SetupView.usbFallback] 为真时,在当前这一步里给一张卡片,是一句说明、命令和复制按钮([onCopyUsbCommand])。
 * [SetupPhase.Unavailable] 时这个环境设置不了手机操作:只有一张说明卡片和「知道了」,不列步骤。
 */
@Composable
fun PhoneSetupContent(
    view: SetupView,
    onStepAction: (SetupStep) -> Unit,
    onFailureFix: (BuiltinShellFix) -> Unit,
    onAllowNotifications: () -> Unit,
    onConfirmStep: (SetupStep) -> Unit,
    onSubmit: (code: String, port: Int?) -> Unit,
    onClose: () -> Unit,
    headsUpLowered: Boolean = false,
    onOpenHeadsUp: () -> Unit = {},
    onAppInfo: () -> Unit = {},
    onSkipAccessibility: () -> Unit = {},
    onRevisit: (SetupStep?) -> Unit = {},
    onboarding: Boolean = false,
    onOpenPairingChannel: () -> Unit = {},
    onDiagnostics: (() -> Unit)? = null,
    scanning: Boolean = false,
    onConnectPort: ((Int) -> Unit)? = null,
    usbCommand: String? = null,
    onAskUsb: () -> Unit = {},
    onCopyUsbCommand: () -> Unit = {},
    onSwitchToWireless: (() -> Unit)? = null,
    assistPairing: Boolean = false,
    assistAccessibility: Boolean = false,
    assistDeveloperOptions: Boolean = false,
    onManualDeveloperOptions: () -> Unit = {},
    assistFailed: Boolean = false,
) {
    val canRevisit = view.phase == SetupPhase.Guide || view.phase == SetupPhase.Failed
    fun revisitable(step: SetupStep) = canRevisit && step != view.current && step in PhoneSetupFlow.REVISITABLE &&
        view.marks.getValue(step) in setOf(StepMark.Done, StepMark.Skipped, StepMark.Failed)
    var moreOpen by remember { mutableStateOf(false) }
    PlainListTheme {
        val c = MikaTheme.colors
        PageBackground {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.navigationBars)) {
                val moreLabel = stringResource(R.string.more)
                TopBar(
                    PhoneSetupCopy.BAR_TITLE, MikaIcons.Back, onClose, stringResource(R.string.back),
                    right = onDiagnostics?.let {
                        { Box(Modifier.testTag("setup-more")) { BarIconButton(MikaIcons.More, moreLabel, { moreOpen = true }) } }
                    },
                )
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp)) {
                    if (view.phase == SetupPhase.Unavailable) {
                        // 这个环境没有能起助手的路:只说明,不列走不通的步骤
                        GroupCard {
                            Column(Modifier.padding(16.dp).testTag("setup-unavailable")) {
                                Text(PhoneSetupCopy.UNAVAILABLE, style = MikaType.BodyStrong, color = c.ink)
                                Text(PhoneSetupCopy.UNAVAILABLE_REASON, Modifier.padding(top = 6.dp), style = MikaType.Caption, color = c.ink2)
                            }
                        }
                    } else {
                        val working = view.phase == SetupPhase.Working
                        val at = view.current ?: SetupStep.Connect.takeIf { working }
                        if (view.phase == SetupPhase.Success) {
                            StateCard(
                                MikaIcons.Check, PhoneSetupCopy.SUCCESS_LINE, PhoneSetupCopy.SUCCESS_SUB, tone = TileTone.Ok,
                                modifier = Modifier.testTag("setup-success"),
                            )
                            if (view.restart == HelperRestart.UsbCommand && onSwitchToWireless != null) {
                                MikaButton(
                                    stringResource(R.string.phone_switch_wireless_action),
                                    onSwitchToWireless,
                                    Modifier.fillMaxWidth().padding(top = 10.dp).testTag("setup-switch-wireless"),
                                    kind = ButtonKind.Secondary,
                                    size = ButtonSize.Medium,
                                )
                            }
                        } else if (at != null && at in view.order) {
                            GroupLabel(PhoneSetupCopy.progress(view.order.indexOf(at) + 1, view.order.size), Modifier.padding(start = 16.dp))
                        }
                        GroupCard {
                            view.order.forEachIndexed { index, step ->
                                val mark = view.marks.getValue(step)
                                val connecting = working && step == SetupStep.Connect
                                val value = when (mark) {
                                    StepMark.Done -> PhoneSetupCopy.step(step).done
                                    StepMark.Skipped -> PhoneSetupCopy.ACCESSIBILITY_SKIPPED
                                    else -> null
                                }
                                StepRow(
                                    step, index + 1, mark, expanded = step == view.current || connecting, first = index == 0, value = value,
                                    onClick = if (revisitable(step)) ({ onRevisit(step) }) else null,
                                ) {
                                    if (step == view.current) CurrentStepBody(
                                        step, view, onStepAction, onFailureFix, onAllowNotifications, onOpenPairingChannel, headsUpLowered, onOpenHeadsUp,
                                        onConfirmStep, onSubmit, onAppInfo, onSkipAccessibility, onRevisit, onDiagnostics, onConnectPort,
                                        assistPairing, assistAccessibility, assistDeveloperOptions, onManualDeveloperOptions, assistFailed,
                                        onAskUsb = if (usbCommand != null && !view.usbFallback) onAskUsb else null,
                                        onSwitchToWireless = onSwitchToWireless,
                                    )
                                    if (connecting) {
                                        if (view.connectionStalled) {
                                            Text(PhoneSetupCopy.failure(BuiltinShellFailure.ConnectFailed).body,
                                                Modifier.padding(top = 6.dp), style = MikaType.Caption, color = c.ink2)
                                            PillButton(PhoneSetupCopy.fixLabel(BuiltinShellFix.Retry), primary = true, tag = "setup-connect-retry") {
                                                onFailureFix(BuiltinShellFix.Retry)
                                            }
                                        } else WorkingLine(scanning)
                                    }
                                    if (usbCommand != null && view.usbFallback && (step == view.current || connecting)) {
                                        UsbStartCard(view.restart, usbCommand, onCopyUsbCommand)
                                    }
                                }
                            }
                        }
                        FooterNote(if (view.phase == SetupPhase.Success) PhoneSetupCopy.successNote(view.restart) else PhoneSetupCopy.INTRO_SHORT)
                    }
                }
                Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp)) {
                    if (onboarding) ProgressDots(Onboarding.DOTS, Onboarding.dot(OnboardingStep.Phone), Modifier.padding(bottom = 8.dp))
                    when (view.phase) {
                        SetupPhase.Success -> MikaButton(
                            if (onboarding) PhoneSetupCopy.START_USING else PhoneSetupCopy.SUCCESS_DONE, onClose,
                            Modifier.fillMaxWidth().testTag("setup-done"),
                        )
                        SetupPhase.Unavailable -> MikaButton(stringResource(R.string.ok_got_it), onClose, Modifier.fillMaxWidth().testTag("setup-got-it"))
                        // 正在连接、连不上时也能先离开,之后在设置里接着弄
                        SetupPhase.Guide, SetupPhase.Working, SetupPhase.Failed -> MikaButton(
                            PhoneSetupCopy.LATER, onClose, Modifier.fillMaxWidth().testTag("setup-later"),
                            kind = ButtonKind.Text, size = ButtonSize.Medium,
                        )
                    }
                }
            }
        }
        if (moreOpen && onDiagnostics != null) {
            ActionSheet(null, listOf(SheetAction(PhoneSetupCopy.DIAGNOSTICS, MikaIcons.Copy, onClick = onDiagnostics)), onDismiss = { moreOpen = false })
        }
    }
}

/**
 * 另一条路:用电脑经 USB 数据线起助手。放在当前这一步里:标题、一句说明、命令和复制按钮。
 * 助手本来就是这样起的([HelperRestart.UsbCommand])时,标题说「再运行一次」。
 */
@Composable
private fun UsbStartCard(restart: HelperRestart, command: String, onCopy: () -> Unit) {
    val c = MikaTheme.colors
    val (title, body) = PhoneSetupCopy.usbCard(restart)
    Column(Modifier.padding(top = 12.dp).fillMaxWidth().background(c.bg, MikaShapes.Chip).padding(12.dp).testTag("setup-usb")) {
        Text(title, style = MikaType.BodyStrong, color = c.ink)
        Text(body, Modifier.padding(top = 2.dp), style = MikaType.Caption, color = c.ink2)
        Text(
            command, Modifier.padding(top = 8.dp).fillMaxWidth().background(c.surface, MikaShapes.Tile).padding(10.dp).testTag("setup-usb-command"),
            fontFamily = FontFamily.Monospace, style = MikaType.Hint, color = c.ink,
        )
        PillButton(PhoneSetupCopy.USB_COPY, primary = false, tag = "setup-usb-copy", onClick = onCopy)
    }
}

/** 清单里的一行:左边是记号(做完打勾、当前一步实心编号、没轮到的空心编号),右边标题和灰字状态;[expanded] 时下面放这一步的内容。 */
@Composable
private fun StepRow(
    step: SetupStep,
    number: Int,
    mark: StepMark,
    expanded: Boolean,
    first: Boolean,
    value: String?,
    onClick: (() -> Unit)?,
    body: @Composable () -> Unit,
) {
    val c = MikaTheme.colors
    val title = PhoneSetupCopy.step(step).title
    Column(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).testTag("setup-step-${step.name}")) {
        if (!first) Hairline(start = 60.dp)
        Row(
            Modifier.fillMaxWidth().heightIn(min = MikaSize.RowMin).padding(horizontal = 16.dp),
            verticalAlignment = if (expanded) Alignment.Top else Alignment.CenterVertically,
        ) {
            StepMarker(number, mark, expanded)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f).padding(vertical = if (expanded) 15.dp else 11.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        title, Modifier.weight(1f), style = if (expanded) MikaType.BodyStrong else MikaType.Body,
                        color = if (mark == StepMark.Todo || mark == StepMark.Skipped) c.ink3 else c.ink,
                    )
                    value?.let { Text(it, Modifier.padding(start = 12.dp), style = MikaType.Value, color = c.ink3) }
                    if (onClick != null) RowChevron()
                }
                body()
            }
        }
    }
}

@Composable
private fun StepMarker(n: Int, mark: StepMark, expanded: Boolean) {
    val c = MikaTheme.colors
    Box(Modifier.width(30.dp).then(if (expanded) Modifier.padding(top = 14.dp) else Modifier), contentAlignment = Alignment.Center) {
        when (mark) {
            StepMark.Done -> Icon(MikaIcons.Check, null, Modifier.size(20.dp), tint = c.ink)
            StepMark.Failed -> Icon(MikaIcons.Exclaim, null, Modifier.size(20.dp), tint = c.bad)
            StepMark.Current -> Box(Modifier.size(24.dp).background(c.accent, CircleShape), contentAlignment = Alignment.Center) {
                Text("$n", style = MikaType.Label.copy(fontWeight = FontWeight.Bold), color = c.onAccent)
            }
            StepMark.Todo, StepMark.Skipped -> Box(
                Modifier.size(24.dp).border(1.dp, c.ink3.copy(alpha = 0.5f), CircleShape), contentAlignment = Alignment.Center,
            ) {
                Text(if (mark == StepMark.Skipped) "–" else "$n", style = MikaType.Hint.copy(fontWeight = FontWeight.SemiBold), color = c.ink3)
            }
        }
    }
}

/** 当前一步里的一个按钮:第一个 [primary] 的画成主按钮,其余都是文字链接。 */
private class StepAction(val text: String, val tag: String, val primary: Boolean, val onClick: () -> Unit)

@Composable
private fun CurrentStepBody(
    step: SetupStep,
    view: SetupView,
    onStepAction: (SetupStep) -> Unit,
    onFailureFix: (BuiltinShellFix) -> Unit,
    onAllowNotifications: () -> Unit,
    onOpenPairingChannel: () -> Unit,
    headsUpLowered: Boolean,
    onOpenHeadsUp: () -> Unit,
    onConfirmStep: (SetupStep) -> Unit,
    onSubmit: (String, Int?) -> Unit,
    onAppInfo: () -> Unit,
    onSkipAccessibility: () -> Unit,
    onRevisit: (SetupStep?) -> Unit,
    onDiagnostics: (() -> Unit)?,
    onConnectPort: ((Int) -> Unit)?,
    assistPairing: Boolean,
    assistAccessibility: Boolean,
    assistDeveloperOptions: Boolean,
    onManualDeveloperOptions: () -> Unit,
    assistFailed: Boolean,
    onAskUsb: (() -> Unit)?,
    onSwitchToWireless: (() -> Unit)? = null,
) {
    val c = MikaTheme.colors
    val copy = PhoneSetupCopy.step(step)
    if (view.canConfirmAccessibility && step == SetupStep.Accessibility) {
        BodyText(stringResource(R.string.phone_step_a11y_confirm_body))
        StepActions(listOf(StepAction(PhoneSetupCopy.TURNED_ON_NEXT, "setup-confirm", true) { onConfirmStep(step) }))
        return
    }
    val actions = mutableListOf<StepAction>()
    var manualOpen by rememberSaveable(step) { mutableStateOf(false) }
    // 少见的情况:自动没成、出错、要回前面哪一步、通知有问题。只在发生时出现,各是一块浅色底
    if (assistFailed && step != SetupStep.Accessibility && step != SetupStep.Connect) {
        Notice(stringResource(R.string.phone_assist_failed), "setup-assist-failed")
    }
    view.failure?.let { f ->
        val fc = PhoneSetupCopy.failure(f.reason)
        Column(Modifier.padding(top = 8.dp).fillMaxWidth().background(c.badSoft, MikaShapes.Chip).padding(horizontal = 12.dp, vertical = 9.dp)) {
            Text(fc.title, style = MikaType.BodyStrong, color = c.bad)
            Text(fc.body, Modifier.padding(top = 2.dp), style = MikaType.Caption, color = c.ink2)
        }
        // 电脑 USB 启动的助手停了: 优先提供一键改用本机无线直接启动(永久免电脑/免 USB),不再把用户锁死在 USB 命令卡片里
        if (f.reason == BuiltinShellFailure.UsbHelperStopped && onSwitchToWireless != null) {
            actions += StepAction(
                stringResource(R.string.phone_switch_wireless_action),
                "setup-switch-wireless",
                true,
                onSwitchToWireless,
            )
        }
        // 要再运行 USB 命令时,下面的卡片里就有命令和复制按钮,不再重复一个
        if (f.fix != BuiltinShellFix.RunUsbCommand || !view.usbFallback) {
            actions += StepAction(PhoneSetupCopy.fixLabel(f.fix), "setup-fix", true) { onFailureFix(f.fix) }
        }
        if (view.phase == SetupPhase.Failed) onDiagnostics?.let { actions += StepAction(PhoneSetupCopy.DIAGNOSTICS, "setup-diagnostics-failed", false, it) }
    }
    // 没成功时最可能的原因在前面哪一步:说清楚,给回去的按钮
    view.suspect?.let { s ->
        Notice(PhoneSetupCopy.suspect(s), "setup-suspect")
        actions += StepAction(PhoneSetupCopy.goBackTo(s.step), "setup-suspect-back", view.failure == null) { onRevisit(s.step) }
    }
    // 没有无障碍时配对码只能填在通知里:通知发不出来就先修它,这是这一步的主按钮
    val fixNotificationsFirst = step == SetupStep.PairingCode && view.needsNotifications && !view.autoRead
    if (step == SetupStep.PairingCode) {
        when (view.notifyIssue) {
            PairingNotifyIssue.NotificationsOff -> {
                Notice(PhoneSetupCopy.NEED_NOTIFICATIONS, null)
                actions += StepAction(PhoneSetupCopy.ALLOW_NOTIFICATIONS, "setup-notify-fix", fixNotificationsFirst, onAllowNotifications)
            }
            PairingNotifyIssue.ChannelOff -> {
                Notice(PhoneSetupCopy.PAIRING_CHANNEL_OFF, null)
                actions += StepAction(PhoneSetupCopy.OPEN_PAIRING_CHANNEL, "setup-notify-fix", fixNotificationsFirst, onOpenPairingChannel)
            }
            // 不弹出也能下拉去填:只提醒,不抢主按钮;无障碍开着时用不上通知,不提
            PairingNotifyIssue.NotHeadsUp -> if (!view.autoRead) {
                Notice(PhoneSetupCopy.PAIRING_LOWERED, "setup-pairing-lowered")
                actions += StepAction(PhoneSetupCopy.OPEN_HEADS_UP, "setup-pairing-lowered-open", false, onOpenPairingChannel)
            }
            null -> Unit
        }
        if (headsUpLowered && !view.needsNotifications) {
            Notice(PhoneSetupCopy.HEADS_UP_LOWERED, "setup-heads-up")
            actions += StepAction(PhoneSetupCopy.OPEN_HEADS_UP, "setup-heads-up-open", false, onOpenHeadsUp)
        }
    }

    // 一句说明。配对一步:无障碍开着就说 Mika 自己读码;没开就是三行「在通知里填码」
    val assistedDeveloper = assistDeveloperOptions && step == SetupStep.DeveloperOptions
    val a11y = step == SetupStep.Accessibility
    when {
        step == SetupStep.PairingCode && (assistPairing || view.autoRead) -> BodyText(
            if (assistPairing) stringResource(R.string.phone_step_pair_assisted_body) else PhoneSetupCopy.AUTO_READ_HINT, "setup-pairing-hint",
        )
        step == SetupStep.PairingCode -> NotifyGuide()
        a11y && assistAccessibility -> BodyText(stringResource(R.string.phone_step_a11y_assisted_body))
        assistedDeveloper -> BodyText(stringResource(R.string.phone_step_dev_assisted_body))
        assistPairing && step == SetupStep.WirelessDebugging -> BodyText(stringResource(R.string.phone_step_wireless_assisted_body))
        // 连接失败时上面的出错说明已经说了怎么办,不再说「几秒钟就好」
        step == SetupStep.Connect && view.failure != null -> Unit
        else -> BodyText(copy.body)
    }
    if (step == SetupStep.PairingCode && view.portFound && !view.autoRead) {
        Text(PhoneSetupCopy.PORT_FOUND, Modifier.padding(top = 4.dp), style = MikaType.Caption, color = c.ok)
    }

    // 一个主按钮,其余是文字链接
    // 不能自动协助时和原来一样:无障碍一步推荐跳过,配对后 Mika 自己打开,也不会被「受限制的设置」拦住
    val skipFirst = a11y && !assistAccessibility
    if (skipFirst) actions += StepAction(PhoneSetupCopy.ACCESSIBILITY_SKIP, "setup-skip-a11y", true, onSkipAccessibility)
    if (view.failure == null && copy.action != null) {
        val action = when {
            assistedDeveloper -> stringResource(R.string.phone_step_dev_assisted_action)
            assistPairing -> stringResource(R.string.phone_pair_assisted_action)
            else -> copy.action
        }
        actions += StepAction(action, "setup-action", !skipFirst && !fixNotificationsFirst) { onStepAction(step) }
        if (assistedDeveloper) actions += StepAction(PhoneSetupCopy.DEV_MANUAL, "setup-dev-manual", false, onManualDeveloperOptions)
    }
    if (a11y && view.showAppInfo) actions += StepAction(PhoneSetupCopy.APP_INFO, "setup-app-info", false, onAppInfo)
    if (a11y && !skipFirst) actions += StepAction(PhoneSetupCopy.ACCESSIBILITY_SKIP_MANUAL, "setup-skip-a11y", false, onSkipAccessibility)
    // 读到的开关只是参考:用户说打开了就往下走,哪一步都不会卡死
    if (step in PhoneSetupFlow.CONFIRMABLE) actions += StepAction(PhoneSetupCopy.TURNED_ON_NEXT, "setup-confirm", false) { onConfirmStep(step) }
    if (step == SetupStep.PairingCode) actions += StepAction(PhoneSetupCopy.MANUAL_TOGGLE, "setup-manual", false) { manualOpen = !manualOpen }
    if (step == SetupStep.WirelessDebugging) onAskUsb?.let { actions += StepAction(PhoneSetupCopy.USB_ASK, "setup-usb-ask", false, it) }
    if (view.revisiting) actions += StepAction(PhoneSetupCopy.REVISIT_BACK, "setup-revisit-back", false) { onRevisit(null) }
    StepActions(actions)

    if (step == SetupStep.PairingCode && manualOpen) ManualCode(askPort = !view.portFound, onSubmit = onSubmit)
    // 自动找不到端口:让用户照着「无线调试」页面填
    if (step == SetupStep.Connect && view.failure?.reason == BuiltinShellFailure.ConnectFailed) onConnectPort?.let { ConnectPort(it) }
    Trouble(PhoneSetupCopy.trouble(step, assistedDeveloper, view.autoRead))
}

@Composable
private fun BodyText(text: String, tag: String? = null) {
    Text(text, Modifier.padding(top = 6.dp).then(if (tag != null) Modifier.testTag(tag) else Modifier), style = MikaType.Caption, color = MikaTheme.colors.ink2)
}

/** 只在发生时出现的提醒:一块浅黄底,一两句话。 */
@Composable
private fun Notice(text: String, tag: String?) {
    Text(
        text,
        Modifier.padding(top = 8.dp).fillMaxWidth().background(MikaTheme.colors.warnSoft, MikaShapes.Chip)
            .padding(horizontal = 12.dp, vertical = 9.dp).then(if (tag != null) Modifier.testTag(tag) else Modifier),
        style = MikaType.Caption, color = MikaTheme.colors.ink,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StepActions(actions: List<StepAction>) {
    if (actions.isEmpty()) return
    val c = MikaTheme.colors
    val primary = actions.firstOrNull { it.primary }
    val ordered = listOfNotNull(primary) + actions.filter { it !== primary }
    FlowRow(
        Modifier.padding(top = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(18.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        ordered.forEach { a ->
            if (a === primary) {
                MikaButton(a.text, a.onClick, Modifier.testTag(a.tag), kind = ButtonKind.Primary, size = ButtonSize.Medium)
            } else {
                Box(Modifier.heightIn(min = 42.dp).clickable(onClick = a.onClick).testTag(a.tag), contentAlignment = Alignment.CenterStart) {
                    Text(a.text, style = MikaType.Label, color = c.accent)
                }
            }
        }
    }
}

/** 「遇到问题?」:平时收着,点开是几行少见情况的处理办法。 */
@Composable
private fun Trouble(lines: List<String>) {
    if (lines.isEmpty()) return
    val c = MikaTheme.colors
    var open by rememberSaveable(lines) { mutableStateOf(false) }
    Text(
        PhoneSetupCopy.TROUBLE, Modifier.padding(top = 6.dp).clickable { open = !open }.padding(vertical = 4.dp).testTag("setup-trouble"),
        style = MikaType.Hint, color = c.ink3,
    )
    if (!open) return
    lines.forEach { Text("· $it", Modifier.padding(top = 2.dp), style = MikaType.Hint, color = c.ink2) }
}

/** 无障碍没开:三行说清楚配对码怎么填进通知,不用离开配对窗口。 */
@Composable
private fun NotifyGuide() {
    val c = MikaTheme.colors
    Column(Modifier.padding(top = 6.dp).testTag("setup-pairing-guide"), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        PhoneSetupCopy.NOTIFY_GUIDE.forEachIndexed { i, line ->
            Row {
                Text("${i + 1}.", Modifier.width(18.dp), style = MikaType.Caption, color = c.ink3)
                Text(line, Modifier.weight(1f), style = MikaType.Caption, color = c.ink2)
            }
        }
    }
}

/** 通知没弹出来时的兜底:在 App 里直接填码(找不到配对窗口时连带填端口)。 */
@Composable
private fun ManualCode(askPort: Boolean, onSubmit: (String, Int?) -> Unit) {
    var code by rememberSaveable { mutableStateOf("") }
    var port by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    Text(PhoneSetupCopy.MANUAL_HINT, Modifier.padding(top = 4.dp), style = MikaType.Hint, color = MikaTheme.colors.ink3)
    MikaTextField(
        code, { code = it; error = null }, Modifier.fillMaxWidth().padding(top = 6.dp).keepsKeyboard().testTag("setup-code"),
        label = { Text(PhoneSetupCopy.CODE_LABEL) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
    )
    if (askPort) {
        MikaTextField(
            port, { port = it; error = null }, Modifier.fillMaxWidth().padding(top = 6.dp).keepsKeyboard().testTag("setup-port"),
            label = { Text(PhoneSetupCopy.PORT_LABEL) }, supportingText = { Text(PhoneSetupCopy.PORT_HINT) }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
    }
    error?.let { Text(it, Modifier.padding(top = 4.dp), style = MikaType.Hint, color = MikaTheme.colors.bad) }
    PillButton(PhoneSetupCopy.SUBMIT, primary = true, tag = "setup-submit") {
        val c = PairingCode.normalize(code)
        val p = if (askPort && port.isNotBlank()) PairingCode.port(port) else null
        error = when {
            c == null -> PhoneSetupCopy.CODE_INVALID
            askPort && port.isNotBlank() && p == null -> PhoneSetupCopy.PORT_INVALID
            else -> null
        }
        if (error == null && c != null) onSubmit(c, p)
    }
}

/** 用户填的无线调试端口:可能整段粘了「IP 地址和端口」(取最后一个冒号后面)、带空格或全角数字;不在 1–65535 为 null。 */
internal object ConnectPortInput {
    fun parse(text: String): Int? {
        val tail = text.substringAfterLast(':').substringAfterLast('：')
        val digits = tail.filterNot { it.isWhitespace() }.map { c -> if (c in '０'..'９') '0' + (c - '０') else c }.joinToString("")
        return PairingCode.port(digits)
    }
}

/** 连不上时的兜底:填「无线调试」页面上的端口,点「连接」。 */
@Composable
private fun ConnectPort(onConnect: (Int) -> Unit) {
    var port by rememberSaveable { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    MikaTextField(
        port, { port = it; invalid = false }, Modifier.fillMaxWidth().padding(top = 10.dp).keepsKeyboard().testTag("setup-connect-port"),
        label = { Text(PhoneSetupCopy.CONNECT_PORT_LABEL) },
        supportingText = { Text(if (invalid) PhoneSetupCopy.PORT_INVALID else PhoneSetupCopy.CONNECT_PORT_HINT, color = if (invalid) MikaTheme.colors.bad else MikaTheme.colors.ink3) },
        singleLine = true, isError = invalid,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
    PillButton(PhoneSetupCopy.CONNECT_PORT_SUBMIT, primary = false, tag = "setup-connect-port-submit") {
        val p = ConnectPortInput.parse(port)
        invalid = p == null
        if (p != null) onConnect(p)
    }
}

@Composable
private fun WorkingLine(scanning: Boolean) {
    Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CircularProgressIndicator(Modifier.size(14.dp), color = MikaTheme.colors.accent, strokeWidth = 2.dp)
        Text(
            if (scanning) PhoneSetupCopy.SCANNING_PORTS else PhoneSetupCopy.WORKING, Modifier.testTag("setup-working"),
            style = MikaType.Caption, color = MikaTheme.colors.ink2,
        )
    }
}

@Composable
private fun PillButton(text: String, primary: Boolean, tag: String? = null, onClick: () -> Unit) {
    MikaButton(
        text, onClick, Modifier.padding(top = 10.dp).then(if (tag != null) Modifier.testTag(tag) else Modifier),
        kind = if (primary) ButtonKind.Primary else ButtonKind.Tonal, size = ButtonSize.Small,
    )
}

// ---------- 设置页「高级」 ----------

// ---------- 对话页 ----------

/** 任务要用手机而手机操作没准备好时,任务卡片下面的一行。 */
@Composable
fun PhoneSetupLine(onOpen: () -> Unit) {
    val shape = MikaShapes.Card
    Row(
        Modifier.fillMaxWidth().padding(bottom = 12.dp).cardSurface(MikaTheme.colors, shape)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(PhoneSetupCopy.DEGRADED_LINE, Modifier.weight(1f), style = MikaType.Caption, color = MikaTheme.colors.ink2)
        Text(
            PhoneSetupCopy.DEGRADED_ACTION, Modifier.clickable(onClick = onOpen).padding(4.dp).testTag("phone-setup-open"),
            style = MikaType.Body.copy(fontWeight = FontWeight.SemiBold), color = MikaTheme.colors.accent,
        )
    }
}
