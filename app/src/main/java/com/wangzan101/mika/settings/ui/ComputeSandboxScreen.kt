package com.wangzan101.mika.settings.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.cap.computesandbox.ComputeSandboxConfig
import com.wangzan101.mika.cap.computesandbox.QrCodeScannerDialog
import com.wangzan101.mika.core.cap.computesandbox.SandboxPairingUri
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.FooterNote
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.GroupLabel
import com.wangzan101.mika.ui.components.Hairline
import com.wangzan101.mika.ui.components.InputRow
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.MikaDialog
import com.wangzan101.mika.ui.components.MikaSwitch
import com.wangzan101.mika.ui.components.MikaTextField
import com.wangzan101.mika.ui.components.PageScaffold
import com.wangzan101.mika.ui.components.RowValue
import com.wangzan101.mika.ui.components.SegmentedControl
import com.wangzan101.mika.ui.components.StateCard
import com.wangzan101.mika.ui.components.TileTone
import com.wangzan101.mika.ui.components.ValueTone
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaShapes
import com.wangzan101.mika.ui.theme.MikaSize
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.launch

private const val VPS_INSTALL_CMD =
    "curl -fsSL https://raw.githubusercontent.com/liuanasd/mika/main/sandbox-server/install.sh | sudo bash"

private val TIMEOUT_OPTIONS = listOf(30, 60, 120, 300)

/**
 * 设置 › 高级 › 计算沙盒（BYO-VPS Sandbox）。
 * 所有连接凭据仅以 AndroidKeyStore AES-GCM 密文保存在本机，SSH 仅作回环端口转发。
 */
@Composable
fun ComputeSandboxScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as MikaApp
    val manager = remember { app.computeSandbox }
    val saved by manager.config.collectAsState()
    val runtime by manager.runtime.collectAsState()
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val c = MikaTheme.colors

    var draft by remember { mutableStateOf(saved) }
    var lastSavedSig by remember { mutableStateOf(saved.connectionSignature()) }
    LaunchedEffect(saved) {
        val sig = saved.connectionSignature()
        if (sig != lastSavedSig) {
            draft = saved
            lastSavedSig = sig
        }
    }

    var showManual by rememberSaveable { mutableStateOf(false) }
    var showScanner by remember { mutableStateOf(false) }
    var showPasteDialog by remember { mutableStateOf(false) }
    var pasteInput by remember { mutableStateOf("") }
    var pairingBanner by remember { mutableStateOf<String?>(null) }
    var pairingError by remember { mutableStateOf<String?>(null) }
    var copiedInstall by remember { mutableStateOf(false) }
    var confirmAllowNet by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var opMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(saved.enabled, saved.verified) {
        if (saved.enabled && saved.verified) {
            manager.refreshHealth()
        }
    }

    fun applyPairingText(raw: String) {
        pairingError = null
        SandboxPairingUri.parse(raw).onSuccess { payload ->
            draft = draft.applyPairing(payload)
            pairingBanner = "已自动填充 ${draft.maskedHost()}:${draft.sshPort}，请点击「保存并自检」验证连通性"
            showManual = true
        }.onFailure { err ->
            pairingError = err.message ?: "无法解析配对串"
        }
    }

    PageScaffold(stringResource(R.string.compute_sandbox_title), onBack) {
        // 1. 顶部实时状态卡片
        val ready = saved.enabled && saved.verified
        val health = runtime.health
        val isoMode = health?.isolationMode ?: saved.lastIsolationMode
        val isoName = if (isoMode == "gvisor") "gVisor (runsc)" else "受限 Docker"
        val statusTitle = when {
            runtime.checking -> "正在执行三项健康自检..."
            ready && runtime.lastError == null -> "已就绪 · $isoName"
            ready && runtime.lastError != null -> "隧道异常 · 等待恢复"
            saved.host.isNotBlank() -> "配置待验证（未启用）"
            else -> "未配置远程计算沙盒"
        }
        val statusDetail = when {
            ready && health != null ->
                "主机 ${saved.maskedHost()} · 可用内存 ${health.freeMemMb}/${health.totalMemMb} MiB · 容器限额 ${health.memLimit} · 活跃容器 ${health.activeContainers}"
            ready && saved.lastFreeMemMb != null ->
                "主机 ${saved.maskedHost()} · 上次可用内存 ${saved.lastFreeMemMb} MiB${runtime.lastError?.let { "\n$it" } ?: ""}"
            else -> "仅在保存并全部通过三项自检后，才允许 Agent 调用远程沙盒工具"
        }
        val cardTone = when {
            ready && runtime.lastError == null -> TileTone.Ok
            ready -> TileTone.Warn
            else -> TileTone.Neutral
        }
        val cardIcon = if (ready && runtime.lastError == null) MikaIcons.Check else MikaIcons.Terminal
        StateCard(cardIcon, statusTitle, statusDetail, cardTone) {
            if (ready) {
                MikaButton(
                    text = "刷新",
                    onClick = { scope.launch { manager.refreshHealth() } },
                    kind = ButtonKind.Tonal,
                    size = ButtonSize.Small,
                )
            }
        }

        // 2. 第一步：一键复制 VPS 安装命令
        GroupLabel("第一步：在你的 Linux VPS 上部署守护进程")
        GroupCard {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "以 root 身份在 VPS 终端运行以下一行命令（仅监听 127.0.0.1:18765，无 Shell 专用账号 + 自动优先开启 gVisor）：",
                    style = MikaType.Caption,
                    color = c.ink3,
                )
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(c.fill, MikaShapes.Tile)
                        .padding(12.dp),
                ) {
                    Text(
                        VPS_INSTALL_CMD,
                        style = MikaType.Caption.copy(fontFamily = FontFamily.Monospace),
                        color = c.ink,
                    )
                }
                MikaButton(
                    text = if (copiedInstall) "已复制安装命令" else "一键复制安装命令",
                    onClick = {
                        clipboard.setText(AnnotatedString(VPS_INSTALL_CMD))
                        copiedInstall = true
                    },
                    modifier = Modifier.fillMaxWidth(),
                    kind = ButtonKind.Secondary,
                    size = ButtonSize.Medium,
                )
            }
        }

        // 3. 第二步：扫码或粘贴配对串 + 保存自检
        GroupLabel("第二步：配对与健康自检")
        GroupCard {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MikaButton(
                        text = "扫码配对",
                        onClick = { showScanner = true },
                        modifier = Modifier.weight(1f),
                        kind = ButtonKind.Primary,
                        size = ButtonSize.Medium,
                    )
                    MikaButton(
                        text = "粘贴配对串",
                        onClick = {
                            val clipText = clipboard.getText()?.text?.trim().orEmpty()
                            if (clipText.startsWith(SandboxPairingUri.SCHEME, ignoreCase = true)) {
                                applyPairingText(clipText)
                            } else {
                                pasteInput = clipText
                                showPasteDialog = true
                            }
                        },
                        modifier = Modifier.weight(1f),
                        kind = ButtonKind.Secondary,
                        size = ButtonSize.Medium,
                    )
                }

                if (!pairingBanner.isNullOrBlank()) {
                    Text(pairingBanner!!, style = MikaType.Caption, color = c.ok)
                }
                if (!pairingError.isNullOrBlank()) {
                    Text(pairingError!!, style = MikaType.Caption, color = c.bad)
                }
            }

            Hairline(start = 16.dp)
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { showManual = !showManual }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("查看/修改连接参数", style = MikaType.Body, color = c.ink)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    RowValue(if (draft.host.isBlank()) "未填写" else draft.maskedHost())
                    Icon(
                        MikaIcons.Chevron,
                        null,
                        Modifier.size(MikaSize.SmallIcon).rotate(if (showManual) 90f else 0f),
                        tint = c.ink3,
                    )
                }
            }

            if (showManual) {
                InputRow(
                    label = "VPS IP",
                    value = draft.host,
                    onChange = { draft = draft.copy(host = it) },
                    placeholder = "例如 203.0.113.10",
                    first = false,
                )
                InputRow(
                    label = "SSH 端口",
                    value = draft.sshPort.toString(),
                    onChange = { v -> v.toIntOrNull()?.let { draft = draft.copy(sshPort = it) } },
                    placeholder = "22",
                    keyboard = KeyboardType.Number,
                )
                InputRow(
                    label = "隧道账号",
                    value = draft.username,
                    onChange = { draft = draft.copy(username = it) },
                    placeholder = "aura-tunnel",
                )
                InputRow(
                    label = "远端端口",
                    value = draft.remoteDaemonPort.toString(),
                    onChange = { v -> v.toIntOrNull()?.let { draft = draft.copy(remoteDaemonPort = it) } },
                    placeholder = "18765",
                    keyboard = KeyboardType.Number,
                )
                InputRow(
                    label = "Token",
                    value = draft.bearerToken,
                    onChange = { draft = draft.copy(bearerToken = it) },
                    placeholder = "Bearer Token",
                    secret = true,
                )
                InputRow(
                    label = "Ed25519 私钥",
                    value = draft.privateKeyPem,
                    onChange = { draft = draft.copy(privateKeyPem = it) },
                    placeholder = "-----BEGIN OPENSSH PRIVATE KEY-----",
                    secret = true,
                )
                InputRow(
                    label = "主机指纹",
                    value = draft.hostFingerprint.orEmpty(),
                    onChange = { draft = draft.copy(hostFingerprint = it.ifBlank { null }) },
                    placeholder = "SHA256:...（必填，扫码自动填充）",
                )
            }

            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                MikaButton(
                    text = if (runtime.checking) "自检中..." else "保存并执行三项健康自检",
                    onClick = {
                        pairingError = null
                        opMessage = null
                        scope.launch {
                            val report = manager.verifyAndEnable(draft)
                            if (report.passed) {
                                opMessage = "三项健康自检全部通过，计算沙盒已启用"
                            }
                        }
                    },
                    enabled = !runtime.checking && draft.host.isNotBlank() && draft.bearerToken.isNotBlank() &&
                        draft.privateKeyPem.isNotBlank() &&
                        com.wangzan101.mika.cap.computesandbox.SshTunnelManager.configuredFingerprint(draft.hostFingerprint) != null,
                    modifier = Modifier.fillMaxWidth(),
                    kind = ButtonKind.Primary,
                    size = ButtonSize.Medium,
                )

                if (runtime.checkSteps.isNotEmpty()) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(c.fill, MikaShapes.Tile)
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (step in runtime.checkSteps) {
                            val prefix = if (step.passed) "✓" else "✕"
                            val color = if (step.passed) c.ok else if (runtime.checking) c.ink2 else c.bad
                            Text(
                                "$prefix ${step.index}. ${step.title}：${step.detail}",
                                style = MikaType.Caption,
                                color = color,
                            )
                        }
                    }
                }

                if (!runtime.lastError.isNullOrBlank() && !runtime.checking) {
                    Text(runtime.lastError!!, style = MikaType.Caption, color = c.bad)
                }
                if (!opMessage.isNullOrBlank()) {
                    Text(opMessage!!, style = MikaType.Caption, color = c.ok)
                }
            }
        }
        FooterNote("凭据全部经 AndroidKeyStore AES-GCM 加密保存在本机，绝不上传第三方服务器；不会向沙盒容器注入任何模型 API Key。")

        // 4. 轻量运维控制
        GroupLabel("运维与安全控制")
        GroupCard {
            ListRow(
                icon = MikaIcons.Globe,
                title = "允许沙盒容器联网",
                note = "默认关闭（--network=none）。开启后容器可通过 --network=bridge 访问外网下载依赖",
                first = true,
            ) {
                MikaSwitch(
                    checked = saved.allowNetwork,
                    onCheckedChange = { wantOn ->
                        if (wantOn) {
                            confirmAllowNet = true
                        } else {
                            manager.setAllowNetwork(false)
                        }
                    },
                )
            }

            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("单次命令默认超时", style = MikaType.Body, color = c.ink)
                    Text("${saved.defaultTimeoutSec} 秒", style = MikaType.Value, color = c.ink3)
                }
                val selectedIdx = TIMEOUT_OPTIONS.indexOfFirst { it == saved.defaultTimeoutSec }.let { if (it >= 0) it else 1 }
                SegmentedControl(
                    options = TIMEOUT_OPTIONS.map { "${it}s" },
                    selected = selectedIdx,
                    onSelect = { idx -> manager.setDefaultTimeoutSec(TIMEOUT_OPTIONS[idx]) },
                )
            }

            if (ready) {
                ListRow(
                    icon = MikaIcons.Refresh,
                    title = "一键重置沙盒",
                    subtitle = "销毁并重建当前隔离容器与工作区",
                    onClick = { confirmReset = true },
                ) {
                    RowValue("重置", tone = ValueTone.Warn)
                }
                ListRow(
                    icon = MikaIcons.Power,
                    title = "停用计算沙盒",
                    subtitle = "保留加密配置但停止对 Agent 注入沙盒工具",
                    onClick = {
                        manager.disable()
                        opMessage = "已停用计算沙盒"
                    },
                )
            }

            if (saved.host.isNotBlank()) {
                ListRow(
                    icon = MikaIcons.Trash,
                    title = "清除本地沙盒配置",
                    titleColor = c.bad,
                    onClick = { confirmClear = true },
                )
            }
        }
    }

    if (showScanner) {
        QrCodeScannerDialog(
            onDecoded = { raw ->
                showScanner = false
                applyPairingText(raw)
            },
            onDismiss = { showScanner = false },
        )
    }

    if (showPasteDialog) {
        MikaDialog(
            onDismissRequest = { showPasteDialog = false },
            title = { Text("粘贴配对串") },
            text = {
                MikaTextField(
                    value = pasteInput,
                    onValueChange = { pasteInput = it },
                    placeholder = { Text("aura-sandbox://v1?h=...") },
                    minLines = 3,
                    maxLines = 6,
                )
            },
            confirmButton = {
                TextButton({
                    showPasteDialog = false
                    applyPairingText(pasteInput)
                }) { Text("解析填充") }
            },
            dismissButton = {
                TextButton({ showPasteDialog = false }) { Text("取消") }
            },
        )
    }

    if (confirmAllowNet) {
        MikaDialog(
            onDismissRequest = { confirmAllowNet = false },
            title = { Text("开启沙盒容器联网？") },
            text = {
                Text(
                    "开启后容器内的代码可以通过 VPS 网络发起外部请求（如 pip 安装包或请求网页），但仍然保持只读根文件系统且绝不会注入你的大模型 API Key。",
                )
            },
            confirmButton = {
                TextButton({
                    confirmAllowNet = false
                    manager.setAllowNetwork(true)
                }) { Text("确认开启") }
            },
            dismissButton = {
                TextButton({ confirmAllowNet = false }) { Text("保持离线") }
            },
        )
    }

    if (confirmReset) {
        MikaDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("重置远程计算沙盒？") },
            text = { Text("将销毁默认会话容器并清空其 /workspace 目录后重新启动干净容器，不可恢复。") },
            confirmButton = {
                TextButton({
                    confirmReset = false
                    scope.launch {
                        val r = manager.resetSandbox("default")
                        opMessage = if (r.ok) "沙盒容器与工作区已重置" else "重置失败：${r.error}"
                    }
                }) { Text("确认重置") }
            },
            dismissButton = {
                TextButton({ confirmReset = false }) { Text("取消") }
            },
        )
    }

    if (confirmClear) {
        MikaDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清除本地加密配置？") },
            text = { Text("将断开 SSH 隧道并删除手机端加密保存的 VPS IP、Token 与 Ed25519 私钥。") },
            confirmButton = {
                TextButton({
                    confirmClear = false
                    manager.clearConfig()
                    draft = ComputeSandboxConfig()
                    pairingBanner = null
                    opMessage = "本地沙盒凭据已清除"
                }) { Text("确认清除") }
            },
            dismissButton = {
                TextButton({ confirmClear = false }) { Text("取消") }
            },
        )
    }
}
