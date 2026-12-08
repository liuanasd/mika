package com.wangzan101.mika.mcp.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.remote.RelayGateway
import com.wangzan101.mika.core.supervise.IssuedSupervisionGrant
import com.wangzan101.mika.core.supervise.SupervisionGrant
import com.wangzan101.mika.core.supervise.SupervisionStore
import com.wangzan101.mika.mcp.McpRuntime
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.FooterNote
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.GroupLabel
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.MikaDialog
import com.wangzan101.mika.ui.components.MikaTextField
import com.wangzan101.mika.ui.components.RowActions
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private data class SupervisableTaskOption(
    val taskId: String,
    val label: String,
    val live: Boolean,
)

@Composable
internal fun SupervisionSection(runtime: McpRuntime, onCopy: (String) -> Unit) {
    val store = runtime.supervisionStore ?: return
    val app = LocalContext.current.applicationContext as MikaApp
    val relayConfig by runtime.relaySettings.config.collectAsState()
    val runs by app.taskState.runs.collectAsState()
    var taskIdInput by remember { mutableStateOf("") }
    var supervisorName by remember { mutableStateOf("Dot") }
    var options by remember { mutableStateOf<List<SupervisableTaskOption>>(emptyList()) }
    var grants by remember { mutableStateOf<List<SupervisionGrant>>(emptyList()) }
    var issued by remember { mutableStateOf<IssuedSupervisionGrant?>(null) }

    fun refreshGrants() {
        grants = store.listGrants().take(12)
    }

    LaunchedEffect(runs) {
        val list = withContext(Dispatchers.IO) {
            val live = runs.map { run ->
                val id = run.mcpExternalId ?: run.conversationId
                val title = run.goal.trim().ifEmpty { id }.take(40)
                SupervisableTaskOption(id, "进行中 · $title", true)
            }
            val recent = if (live.size < 4) {
                app.conversations.listForConsole(4).map { c ->
                    SupervisableTaskOption(c.id, "对话 · ${c.title.ifBlank { c.id }.take(36)}", false)
                }
            } else {
                emptyList()
            }
            (live + recent).distinctBy { it.taskId }.take(5)
        }
        options = list
        if (taskIdInput.isBlank() && list.isNotEmpty()) {
            taskIdInput = list.first().taskId
        }
        refreshGrants()
    }

    val superviseUrl = remember(relayConfig.gateway) {
        relayConfig.gateway?.let { gw ->
            runCatching { RelayGateway.parse(gw).newBuilder().encodedPath("/supervise").build().toString() }.getOrNull()
        }
    }

    GroupLabel("强 AI 单任务监督（默认最小权限）")
    GroupCard {
        ListRow(
            MikaIcons.Key,
            "单任务隔离授权",
            note = "仅开放选定 task_id 的进度与指导注入；不开放整机历史、设置、遥控或其它任务。令牌仅展示一次，可随时撤销。",
            first = true,
        )
        options.forEach { opt ->
            ListRow(
                icon = null,
                title = opt.label,
                note = "task_id: ${opt.taskId}",
                onClick = { taskIdInput = opt.taskId },
            )
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            MikaTextField(
                value = taskIdInput,
                onValueChange = { taskIdInput = it.take(120) },
                label = { Text("目标 task_id") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("supervise-task-id"),
            )
            Spacer(Modifier.height(8.dp))
            MikaTextField(
                value = supervisorName,
                onValueChange = { supervisorName = it.take(64) },
                label = { Text("监督者名称（如 Dot）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("supervise-name"),
            )
        }
        RowActions {
            MikaButton(
                text = "授权监督此任务",
                onClick = {
                    val cleanTask = taskIdInput.trim()
                    val cleanName = supervisorName.trim().ifEmpty { "Dot" }
                    val cleanId = cleanName.lowercase().replace(Regex("[^a-z0-9_-]"), "-").ifEmpty { "supervisor" }
                    if (cleanTask.isNotEmpty()) {
                        issued = store.authorize(cleanTask, cleanId, cleanName)
                        refreshGrants()
                    }
                },
                size = ButtonSize.Small,
                enabled = taskIdInput.isNotBlank(),
                modifier = Modifier.testTag("supervise-authorize"),
            )
            if (superviseUrl != null) {
                MikaButton(
                    text = "复制监督页地址",
                    onClick = { onCopy(superviseUrl) },
                    kind = ButtonKind.Tonal,
                    size = ButtonSize.Small,
                )
            }
        }
    }

    if (grants.isNotEmpty()) {
        GroupCard {
            grants.forEachIndexed { idx, g ->
                val statusText = if (g.active) "有效 · 权限: read_task, steer_task" else "已撤销"
                val timeText = formatGrantTime(g.createdAtMs)
                ListRow(
                    icon = MikaIcons.Key,
                    title = "${g.supervisorName} -> ${g.taskId.take(24)}",
                    note = "$statusText · $timeText",
                    first = idx == 0,
                ) {
                    if (g.active) {
                        MikaButton(
                            text = "撤销",
                            onClick = {
                                store.revoke(g.grantId)
                                refreshGrants()
                            },
                            kind = ButtonKind.Text,
                            size = ButtonSize.Small,
                            modifier = Modifier.testTag("supervise-revoke-${g.grantId}"),
                        )
                    }
                }
            }
        }
    }
    FooterNote("提示：手机本地发起的任务也可单独授权监督。关闭软件前或任务结束后可点「撤销」立即失效。")

    issued?.let { created ->
        MikaDialog(
            onDismissRequest = { issued = null },
            title = { Text("单任务监督令牌（仅显示一次）") },
            text = {
                Column {
                    Text(
                        "监督者 ${created.grant.supervisorName} 仅可查看与指导任务 ${created.grant.taskId}。令牌在磁盘仅保存哈希，关闭此窗口后无法再次查看。",
                        style = MikaType.Body,
                        color = MikaTheme.colors.ink,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        created.rawToken,
                        fontFamily = FontFamily.Monospace,
                        style = MikaType.Body,
                        color = MikaTheme.colors.ink,
                    )
                    if (superviseUrl != null) {
                        Spacer(Modifier.height(6.dp))
                        Text("监督页：$superviseUrl", style = MikaType.Body, color = MikaTheme.colors.ink2)
                    }
                }
            },
            confirmButton = {
                TextButton({
                    onCopy(created.rawToken)
                    issued = null
                }) { Text("复制令牌并关闭") }
            },
            dismissButton = {
                TextButton({ issued = null }) { Text("关闭") }
            },
        )
    }
}

private fun formatGrantTime(ms: Long): String =
    DateTimeFormatter.ofPattern("MM-dd HH:mm").format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))
