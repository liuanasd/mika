package com.wangzan101.mika.cloud

import com.wangzan101.mika.ui.components.PaceMikaDialog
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
    ProtectedConsentDialog(app, review, review::close) { overlayProtected ->
        Surface(shape = MaterialTheme.shapes.large) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("历史授权与撤销", style = MaterialTheme.typography.titleLarge)
                Text("任务尾号 " + review.taskId.takeLast(8) + " · 条款 v1")
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("仅管理旧版签发的历史回执。撤销不影响当前任务，也无法收回此前已外发的内容。")
                    if (!overlayProtected || activity == null) Text("当前无法安全验证身份，暂不能撤销。")
                    val rows = records
                    if (rows == null) {
                        Text("未取得可靠的本机回执，不能变更授权。")
                    } else for (purpose in KnowledgePurpose.entries) {
                        val row = rows.singleOrNull { it.purpose == purpose.name } ?: continue
                        HorizontalDivider()
                        Text(row.appPackage, style = MaterialTheme.typography.bodySmall)
                        Text(purpose.explanation, style = MaterialTheme.typography.titleSmall)
                        Text(when (row.state) {
                            State.REVOKED -> "已收到云端撤销回执"
                            State.UNCONFIRMED -> "上次授权未确认，可尝试撤销"
                            State.REVOKE_PENDING -> "已在本机标记撤销，云端尚未确认"
                            State.ACCEPTED -> "上次云端授权回执到期时间：" + knowledgeDate(row.expiresAt)
                        })
                        if (row.state != State.REVOKED && activity != null && overlayProtected) {
                            PresenceButton("仅撤销此项", enabled = !busy) {
                                if (!busy) {
                                    busy = true
                                    message = null
                                    scope.launch {
                                        try { message = review.decide(activity, purpose, KnowledgeChoice.REVOKE) }
                                        finally { busy = false }
                                    }
                                }
                            }
                        }
                    }
                }
                message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                TextButton(onClick = review::close, modifier = Modifier.fillMaxWidth()) {
                    Text("关闭")
                }
            }
        }
    }
}

/** Keep Mika's own collection pause until the protected UI is removed,
 * even if a concurrent STOP has already released the claimant. */
@Composable
private fun ProtectedConsentDialog(
    app: MikaApp, review: Any, close: () -> Unit, content: @Composable (Boolean) -> Unit,
) {
    LifecycleStartEffect(review) { onStopOrDispose { close() } }
    DisposableEffect(review) {
        val protection = app.appAccess.protectUi()
        onDispose { close(); protection.close() }
    }
    Dialog(
        onDismissRequest = close,
        properties = DialogProperties(dismissOnClickOutside = false, securePolicy = SecureFlagPolicy.SecureOn),
    ) {
        PaceMikaDialog()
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
        content(overlayProtected)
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
