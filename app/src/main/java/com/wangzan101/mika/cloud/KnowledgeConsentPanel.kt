package com.wangzan101.mika.cloud

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewParent
import android.view.Window
import android.widget.Button
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LifecycleStartEffect
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cloud.KnowledgeConsentBook.Row
import com.wangzan101.mika.cloud.KnowledgeConsentBook.State
import com.wangzan101.mika.core.cloud.KnowledgeChoice
import com.wangzan101.mika.core.cloud.KnowledgePurpose
import kotlinx.coroutines.launch

private tailrec fun Context.reviewOwner(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> if (baseContext === this) null else baseContext.reviewOwner()
    else -> null
}

private fun View.reviewWindow(): Window? {
    var current: ViewParent? = parent
    while (current != null) {
        if (current is DialogWindowProvider) return current.window
        current = current.parent
    }
    return null
}

@Composable
internal fun KnowledgeConsentPanel(app: MikaApp, review: KnowledgeTaskReview) {
    val activity = LocalContext.current.reviewOwner()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val book = app.cloud.consentBook
    val change by book.revision.collectAsState()
    val records by produceState<List<Row>?>(null, review, change) {
        value = book.readFor(review.scope, review.taskId)
    }
    LifecycleStartEffect(review) { onStopOrDispose { review.close() } }
    // Keep Mika's own collection pause until the protected UI is removed,
    // even if a concurrent STOP has already released the claimant.
    DisposableEffect(review) {
        val protection = app.appAccess.protectUi()
        onDispose { review.close(); protection.close() }
    }
    Dialog(
        onDismissRequest = review::close,
        properties = DialogProperties(dismissOnClickOutside = false, securePolicy = SecureFlagPolicy.SecureOn),
    ) {
        val view = LocalView.current
        var overlayProtected by remember(view) { mutableStateOf(false) }
        DisposableEffect(view) {
            overlayProtected = Build.VERSION.SDK_INT >= 31 && runCatching {
                val window = view.reviewWindow() ?: return@runCatching false
                window.setHideOverlayWindows(true)
                true
            }.getOrDefault(false)
            onDispose { overlayProtected = false }
        }
        Surface(shape = MaterialTheme.shapes.large) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (review.newTask) "本次数据用途" else "核对与撤销", style = MaterialTheme.typography.titleLarge)
                Text("系统设置 · 任务尾号 " + review.taskId.takeLast(8) + " · 条款 v1")
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("各项独立、默认不授权，不影响普通执行。仅限本次任务的脱敏步骤、控件标记和核对结果，不含密码、财产数据或截图。")
                    Text("由 Mika 现有云端处理，归纳时会调用反代模型。不公开发布。授权最长 7 天，每项单独验证身份，可从「我的」撤销。已外发内容无法收回。")
                    if (review.newTask) Text("90 秒后自动结束选择。未确认的回执可在「我的」核对。")
                    if (!overlayProtected || activity == null) Text("当前无法安全验证身份，不签发授权。")
                    val rows = records
                    if (rows == null) {
                        Text("未取得可靠的本机回执，不能变更授权。")
                    } else for (purpose in KnowledgePurpose.entries) {
                        val row = rows.singleOrNull { it.purpose == purpose.name }
                        if (row == null && !review.newTask) continue
                        HorizontalDivider()
                        Text(purpose.explanation, style = MaterialTheme.typography.titleSmall)
                        Text(when (row?.state) {
                            null -> "尚未选择"
                            State.REVOKED -> "已收到云端撤销回执"
                            State.UNCONFIRMED -> "上次授权未确认，可尝试撤销"
                            State.REVOKE_PENDING -> "已在本机标记撤销，云端尚未确认"
                            State.ACCEPTED -> "上次云端授权回执到期时间：" + knowledgeDate(row.expiresAt)
                        })
                        if (row?.state != State.REVOKED && activity != null && overlayProtected) {
                            val choice = if (row == null) KnowledgeChoice.GRANT else KnowledgeChoice.REVOKE
                            PresenceButton(if (row == null) "仅授权此项" else "仅撤销此项", enabled = !busy) {
                                if (!busy) {
                                    busy = true
                                    message = null
                                    scope.launch {
                                        try { message = review.decide(activity, purpose, choice) }
                                        finally { busy = false }
                                    }
                                }
                            }
                        }
                    }
                }
                message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                TextButton(onClick = review::close, modifier = Modifier.fillMaxWidth()) {
                    Text(if (review.newTask) "结束选择，执行任务" else "关闭")
                }
                if (review.newTask) {
                    TextButton(onClick = {
                        app.cloud.stopTask(review.taskId)
                        review.close()
                    }, modifier = Modifier.fillMaxWidth()) { Text("停止任务") }
                }
            }
        }
    }
}

/** A touch starts a request, never proves authentication. No accessibility-click,
 * exported intent or arbitrary-sign callback stands in for the platform CryptoObject.
 */
@SuppressLint("ClickableViewAccessibility")
@Composable
private fun PresenceButton(label: String, enabled: Boolean, action: () -> Unit) {
    val current by rememberUpdatedState(action)
    AndroidView(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        factory = { context ->
            Button(context).apply {
                filterTouchesWhenObscured = true
                isSaveEnabled = false
                var down = -1L
                val mask = MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED
                setOnTouchListener { v, event ->
                    if (!v.isEnabled || !v.hasWindowFocus() || !event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) ||
                        event.flags and mask != 0 || event.pointerCount != 1 ||
                        event.x < 0f || event.x >= v.width || event.y < 0f || event.y >= v.height) {
                        down = -1L
                    } else when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> down = event.downTime
                        MotionEvent.ACTION_MOVE -> Unit
                        MotionEvent.ACTION_UP -> {
                            val request = down >= 0 && down == event.downTime && event.eventTime - down in 0L..1500L
                            down = -1L
                            if (request) current()
                        }
                        else -> down = -1L
                    }
                    true
                }
            }
        },
        update = { it.text = label; it.isEnabled = enabled },
    )
}
