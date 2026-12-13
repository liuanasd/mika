package com.wangzan101.mika.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.ui.theme.MikaIcons

/**
 * An explicit gesture may dictate into the volatile UI draft. It never submits a goal,
 * starts a capture on permission grant, stores audio, or falls back to a network recognizer.
 */
@Composable
internal fun MikaHoldToTalk(
    onText: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color = Color.Unspecified,
    onUnavailable: () -> Unit = {},
    requestPermission: Boolean = false,
) {
    val context = LocalContext.current
    val onResult by rememberUpdatedState(onText)
    val onError by rememberUpdatedState(onUnavailable)
    val currentEnabled by rememberUpdatedState(enabled)
    val session = remember(context) {
        LocalDictation(context, onResult = { if (currentEnabled) onResult(it) }, onError = { onError() })
    }
    val launcher = if (requestPermission) {
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) onError()
        }
    } else null
    DisposableEffect(session) { onDispose { session.close() } }
    LaunchedEffect(enabled, session) { if (!enabled) session.close() }

    fun start(): Boolean {
        if (!enabled) return false
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (launcher != null) launcher.launch(Manifest.permission.RECORD_AUDIO) else onError()
            return false
        }
        return session.start()
    }

    Box(modifier.size(48.dp)
        .semantics {
            role = Role.Button
            contentDescription = if (session.active) "正在听写，松开结束" else "按住语音输入"
            if (!enabled) disabled()
            else onClick(label = if (session.active) "停止语音输入" else "开始语音输入") {
                if (session.active) { session.finish(); true } else start()
            }
        }
        .pointerInput(session, enabled, launcher) {
            if (enabled) detectTapGestures(onPress = {
                if (start()) {
                    if (tryAwaitRelease()) session.finish() else session.close()
                }
            })
        }, contentAlignment = Alignment.Center) {
        Icon(MikaIcons.Mic, null, Modifier.size(22.dp),
            tint = when {
                session.active -> Color(0xff2879e6)
                tint != Color.Unspecified -> tint
                else -> LocalContentColor.current.copy(alpha = if (enabled) 1f else .45f)
            })
    }
}

private class LocalDictation(
    private val context: Context,
    private val onResult: (String) -> Unit,
    private val onError: () -> Unit,
) {
    var active by mutableStateOf(false)
        private set
    private var receiver: SpeechRecognizer? = null
    private var released = false
    private var result: String? = null
    private val handler = Handler(Looper.getMainLooper())
    private val limit = Runnable { finish() }
    private val replyTimeout = Runnable { complete() }

    fun start(): Boolean {
        if (receiver != null) return false
        if (Build.VERSION.SDK_INT < 31 ||
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false).not()) {
            onError()
            return false
        }
        val voice = runCatching { SpeechRecognizer.createOnDeviceSpeechRecognizer(context) }.getOrNull()
        if (voice == null) { onError(); return false }
        receiver = voice
        released = false
        result = null
        active = true
        val ok = runCatching {
            voice.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
                override fun onPartialResults(partialResults: Bundle?) {
                    if (receiver === voice) take(partialResults)
                }
                override fun onError(error: Int) {
                    if (receiver === voice) {
                        if (released) complete() else {
                            close()
                            this@LocalDictation.onError()
                        }
                    }
                }
                override fun onResults(results: Bundle?) {
                    if (receiver !== voice) return
                    take(results)
                    if (released) complete()
                }
            })
            voice.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            })
        }.isSuccess
        if (!ok) { close(); onError(); return false }
        handler.postDelayed(limit, 30_000L)
        return true
    }

    private fun take(data: Bundle?) {
        data?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()?.trim()?.take(500)?.takeIf { it.isNotBlank() }?.let { result = it }
    }

    fun finish() {
        val voice = receiver ?: return
        if (released) return
        released = true
        active = false
        handler.removeCallbacks(limit)
        if (runCatching { voice.stopListening() }.isSuccess) handler.postDelayed(replyTimeout, 1_800L)
        else complete()
    }

    private fun complete() {
        val value = result
        close()
        if (value.isNullOrBlank()) onError() else onResult(value)
    }

    fun close() {
        handler.removeCallbacks(limit)
        handler.removeCallbacks(replyTimeout)
        val voice = receiver
        receiver = null
        active = false
        released = false
        result = null
        runCatching { voice?.cancel() }
        runCatching { voice?.destroy() }
    }
}
