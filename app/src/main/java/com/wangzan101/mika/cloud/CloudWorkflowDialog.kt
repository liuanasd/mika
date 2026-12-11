package com.wangzan101.mika.cloud

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import kotlinx.coroutines.launch

/** Explicit choice from this device's authorized catalog. No default, local templates, or inferred routing. */
@Composable
internal fun CloudWorkflowDialog(
    app: MikaApp, initialId: String?, draft: String, onDraft: (String) -> Unit, onDismiss: () -> Unit,
    onAccess: () -> Unit, onAccepted: (String) -> Unit,
) {
    val state by app.cloud.state.collectAsState()
    val busy by app.taskState.busy.collectAsState()
    val accessibility by ScreenAccessibility.instance.collectAsState()
    var selected by rememberSaveable(initialId) { mutableStateOf(initialId) }
    var submitting by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(true) }
    var freshCatalog by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var revision by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    val device = state.device
    LaunchedEffect(revision) {
        refreshing = true
        freshCatalog = false
        problem = null
        try {
            app.cloud.refresh()
            freshCatalog = app.cloud.state.value.device != null && app.cloud.state.value.error == null
        } finally { refreshing = false }
    }
    val catalog = state.workflows.map { it.id }
    LaunchedEffect(catalog) { if (selected !in catalog) selected = null }
    val canSubmit = freshCatalog && !refreshing && !submitting && cloudSubmissionReady(
        selected, catalog, draft, device?.remaining ?: 0, accessibility != null, busy, state.ota.requiresUpgrade(),
    )
    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() }, title = { Text("云端工作流") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(when {
                    refreshing -> "正在读取工作流…"
                    device == null -> "此设备尚未连接，请先检查云端接入。"
                    catalog.isEmpty() -> "当前设备没有可用的云端工作流。"
                    else -> "仅选择与需求相符的工作流。没有匹配项时，请勿提交。"
                })
                if (device != null) {
                    for (id in catalog) {
                        TextButton(onClick = { selected = id; problem = null }, enabled = !submitting && !refreshing) {
                            Text(if (id == selected) "✓  $id" else id)
                        }
                    }
                    OutlinedTextField(draft, onDraft, Modifier.fillMaxWidth(), enabled = !submitting,
                        label = { Text("补充要求（可选）") }, maxLines = 4, isError = draft.length > CLOUD_INPUT_LIMIT,
                        supportingText = { Text("${draft.length} / $CLOUD_INPUT_LIMIT") })
                    Text(when {
                        busy -> "此设备已有任务进行中。"
                        accessibility == null -> "无障碍服务未就绪。"
                        else -> "今日任务余额：${device.remaining} / ${device.quota}"
                    }, style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = onAccess, enabled = !submitting) { Text("设备、权限与任务进度") }
                TextButton(onClick = { revision++ }, enabled = !refreshing && !submitting) { Text("刷新工作流") }
                (problem ?: state.error)?.let { Text(cloudError(it), color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val id = selected ?: return@TextButton
                if (!canSubmit || submitting) return@TextButton
                submitting = true
                val sentDraft = draft
                scope.launch {
                    try {
                        val result = app.cloud.submit(id, sentDraft)
                        if (result == null) onAccepted(sentDraft) else problem = result
                    } finally { submitting = false }
                }
            }, enabled = canSubmit) { Text(if (submitting) "正在提交" else "提交任务") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !submitting) { Text("取消") } },
    )
}

internal const val CLOUD_INPUT_LIMIT = 500
internal fun cloudSubmissionReady(id: String?, catalog: List<String>, draft: String, remaining: Int,
    accessible: Boolean, busy: Boolean, mandatoryUpgrade: Boolean): Boolean =
    !id.isNullOrBlank() && id in catalog && draft.length <= CLOUD_INPUT_LIMIT && remaining > 0 &&
        accessible && !busy && !mandatoryUpgrade
