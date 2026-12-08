package com.wangzan101.mika.mcp.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.core.remote.RelayGateway
import com.wangzan101.mika.core.remote.RelayState
import com.wangzan101.mika.mcp.McpRuntime
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.FooterNote
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.GroupLabel
import com.wangzan101.mika.ui.components.InputRow
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.MikaDialog
import com.wangzan101.mika.ui.components.MikaSwitch
import com.wangzan101.mika.ui.components.RowActions
import com.wangzan101.mika.ui.components.TileTone
import com.wangzan101.mika.ui.theme.MikaIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 极简「远程 AI 控制」主卡片：
 * 1. 已配对设备：一键开启/关闭远程 AI 控制、一键复制 Dot 连接说明、一键复制首次授权令牌、随时一键撤销全部外部权限；
 * 2. 未配对设备：已自动预填默认 VPS 地址，只需填一次配对码即可完成长期绑定并自动重连。
 */
@Composable
internal fun RemoteControlSection(
    runtime: McpRuntime,
    onCopy: (String) -> Unit,
) {
    val config by runtime.relaySettings.config.collectAsState()
    val relayState by runtime.relayState.collectAsState()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var pairCode by remember { mutableStateOf("") }
    var customGateway by remember { mutableStateOf(config.gateway ?: McpRuntime.DEFAULT_RELAY_URL) }
    var showServerEdit by remember { mutableStateOf(false) }
    var confirmRevoke by remember { mutableStateOf(false) }

    fun runAction(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        failed = false
        scope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = false
            }
        }
    }

    val controlUrl = runtime.remoteControlUrl()

    GroupLabel("远程 AI 控制（推荐）")
    if (!config.paired) {
        GroupCard {
            ListRow(
                MikaIcons.Link,
                "绑定内置云端控制网关",
                note = "已预填服务地址，仅需在首次绑定时填入配对码，此后自动保持连接与重连。",
                first = true,
            )
            ListRow(
                null,
                "当前网关地址",
                note = customGateway,
                onClick = { showServerEdit = !showServerEdit },
            )
            if (showServerEdit) {
                InputRow(
                    "更换服务器地址",
                    customGateway,
                    { if (!busy) customGateway = it.take(512) },
                    McpRuntime.DEFAULT_RELAY_URL,
                    keyboard = KeyboardType.Uri,
                )
            }
            InputRow(
                "配对码",
                pairCode,
                { if (!busy) pairCode = it.take(64) },
                "输入 8-64 位一次性配对码",
                secret = true,
                keyboard = KeyboardType.Password,
                modifier = Modifier.testTag("remote-pair-code"),
            )
            RowActions {
                MikaButton(
                    if (busy) "正在绑定…" else "一键绑定并开启远程控制",
                    {
                        val code = pairCode.trim()
                        val gw = customGateway.trim()
                        pairCode = ""
                        runAction {
                            runtime.pairRelay(gw, code)
                            runtime.setRelayEnabled(true)
                        }
                    },
                    size = ButtonSize.Small,
                    enabled = !busy && pairCode.trim().length in 8..64 && runCatching { RelayGateway.parse(customGateway) }.isSuccess,
                    modifier = Modifier.testTag("remote-pair-submit"),
                )
            }
        }
        if (failed) FooterNote("绑定失败，请确认网络畅通以及配对码在有效期内。")
        return
    }

    val (statusText, tone) = when {
        !config.enabled -> "未开启 · 关闭后外部 AI 无任何操作权限" to TileTone.Neutral
        relayState == RelayState.Online -> "已连接 VPS · Dot 登录后可直接完整控制" to TileTone.Ok
        relayState == RelayState.Unauthorized -> "配对已失效，请重新绑定网关" to TileTone.Bad
        relayState == RelayState.Incompatible -> "请将手机与网关升级到匹配版本" to TileTone.Bad
        relayState == RelayState.Offline -> "网络波动已断开，正在自动重连…" to TileTone.Neutral
        else -> "正在自动连接 VPS…" to TileTone.Neutral
    }

    GroupCard {
        ListRow(
            MikaIcons.Spark,
            "开启远程 AI 控制",
            note = statusText,
            first = true,
            tone = tone,
            onClick = { runAction { runtime.setRelayEnabled(!config.enabled) } },
        ) {
            MikaSwitch(config.enabled, { on -> runAction { runtime.setRelayEnabled(on) } }, Modifier.testTag("remote-ai-master-switch"), enabled = !busy)
        }
        ListRow(
            MikaIcons.Globe,
            "控制网页地址",
            note = controlUrl,
            onClick = { onCopy(controlUrl) },
        )
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
            RowActions {
                MikaButton(
                    "一键复制 Dot 连接说明",
                    { onCopy(runtime.buildDotConnectionGuide()) },
                    size = ButtonSize.Small,
                    enabled = !busy,
                    modifier = Modifier.testTag("copy-dot-guide"),
                )
                MikaButton(
                    "复制授权令牌（首次登录用）",
                    {
                        runAction {
                            val token = runtime.settings.token()
                            withContext(Dispatchers.Main) { onCopy(token) }
                        }
                    },
                    kind = ButtonKind.Tonal,
                    size = ButtonSize.Small,
                    enabled = !busy && config.enabled,
                    modifier = Modifier.testTag("copy-remote-token"),
                )
            }
            Spacer(Modifier.height(6.dp))
            RowActions {
                MikaButton(
                    "撤销外部授权并重置令牌",
                    { confirmRevoke = true },
                    kind = ButtonKind.Text,
                    size = ButtonSize.Small,
                    enabled = !busy,
                    modifier = Modifier.testTag("revoke-remote-auth"),
                )
            }
        }
    }
    FooterNote("说明：首次把连接说明发给 Dot 后，你只需在它打开页面时贴一次「授权令牌」完成登录；此后手机重连或重启会自动恢复。随时关闭上方开关即可立即切断外部访问。")

    if (confirmRevoke) {
        MikaDialog(
            onDismissRequest = { confirmRevoke = false },
            title = { Text("撤销外部授权并重置令牌") },
            text = { Text("重置后，之前登录过网页或连接过此手机的外部 AI 会立即失效（401），需使用新令牌重新登录。") },
            confirmButton = {
                TextButton({
                    confirmRevoke = false
                    runAction { runtime.revokeRemoteControlTokens() }
                }) { Text("确认撤销并重置") }
            },
            dismissButton = {
                TextButton({ confirmRevoke = false }) { Text("取消") }
            },
        )
    }
}
