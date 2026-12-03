package com.wangzan101.mika.voice.launcher

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.wangzan101.mika.voice.Wav
import com.wangzan101.mika.voice.ondevice.OnDeviceEngines
import com.wangzan101.mika.voice.ondevice.VoicePackCatalog
import com.wangzan101.mika.voice.ondevice.VoicePackStore
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.sqrt

/**
 * 基于 Aura 内置 C++ 原生 `sherpa-onnx` 的离线低功耗语音唤醒与自定义启动监听器：
 * - 静音期仅做轻量级 RMS 能量 VAD 门控（<0.5% CPU），检测到人声段后再送入本地 C++ `sherpa-onnx` 解码；
 * - 命中自定义唤醒词 + 启动词后立即本地直达目标 App（0 网络、0 大模型、延迟 <300ms）。
 */
object VoiceWakeListener {
    private const val TAG = "AuraVoiceWake"
    private const val SAMPLE_RATE = Wav.RATE // 16000 Hz
    private const val FRAME_SAMPLES = 1600   // 100ms per read chunk
    private const val SPEECH_RMS_THRESHOLD = 450.0
    private const val SILENCE_CHUNKS_TO_END = 6 // 600ms silence ends utterance
    private const val MAX_UTTERANCE_CHUNKS = 35 // max 3.5s wake command

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var listenJob: Job? = null

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _lastHeard = MutableStateFlow<String?>(null)
    val lastHeard: StateFlow<String?> = _lastHeard.asStateFlow()

    /** 启动离线语音唤醒监听；缺录音权限或未下载离线语音包时返回友好提示原因（不抛异常）。 */
    @Synchronized
    fun start(context: Context): String? {
        if (_running.value) return null
        val appCtx = context.applicationContext
        if (appCtx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return "请先授予 Aura 麦克风录音权限"
        }
        val store = VoicePackStore(File(appCtx.filesDir, "voice-models"))
        val catalog = runCatching { VoicePackCatalog.load(appCtx) { _, _ -> true } }.getOrNull()
        val pack = catalog?.packs?.firstNotNullOfOrNull { store.installedAny(it) }
            ?: return "请先在「语音设置」中下载任意一个离线语音包（sherpa-onnx）"
        val launcher = AndroidVoiceAppLauncher(appCtx)
        launcher.setWakeEnabled(true)

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(FRAME_SAMPLES * 4)

        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "AudioRecord init failed", t)
            return "麦克风初始化失败：${t.message}"
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return "麦克风未能就绪，可能正被其他应用占用"
        }

        _running.value = true
        listenJob = scope.launch {
            val chunk = ShortArray(FRAME_SAMPLES)
            val utterance = ArrayList<Short>(SAMPLE_RATE * 2)
            var inSpeech = false
            var silenceChunks = 0
            try {
                recorder.startRecording()
                while (isActive && _running.value) {
                    val read = recorder.read(chunk, 0, chunk.size)
                    if (read <= 0) continue
                    val rms = computeRms(chunk, read)
                    if (rms >= SPEECH_RMS_THRESHOLD) {
                        inSpeech = true
                        silenceChunks = 0
                        for (i in 0 until read) utterance.add(chunk[i])
                    } else if (inSpeech) {
                        silenceChunks++
                        for (i in 0 until read) utterance.add(chunk[i])
                        val tooLong = utterance.size >= FRAME_SAMPLES * MAX_UTTERANCE_CHUNKS
                        if (silenceChunks >= SILENCE_CHUNKS_TO_END || tooLong) {
                            val pcm = ShortArray(utterance.size) { utterance[it] }
                            utterance.clear()
                            inSpeech = false
                            silenceChunks = 0
                            decodeAndDispatch(pack, pcm, launcher)
                        }
                    }
                    if (utterance.size >= FRAME_SAMPLES * MAX_UTTERANCE_CHUNKS) {
                        val pcm = ShortArray(utterance.size) { utterance[it] }
                        utterance.clear()
                        inSpeech = false
                        silenceChunks = 0
                        decodeAndDispatch(pack, pcm, launcher)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "VoiceWakeListener loop ended: ${t.message}")
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                _running.value = false
            }
        }
        return null
    }

    @Synchronized
    fun stop(context: Context? = null) {
        _running.value = false
        listenJob?.cancel()
        listenJob = null
        context?.let { AndroidVoiceAppLauncher(it).setWakeEnabled(false) }
    }

    private suspend fun decodeAndDispatch(
        pack: com.wangzan101.mika.voice.ondevice.InstalledVoicePack,
        pcm: ShortArray,
        launcher: AndroidVoiceAppLauncher,
    ) {
        if (pcm.size < SAMPLE_RATE / 3) return
        val text = runCatching {
            OnDeviceEngines.shared.engine(pack).transcribe(pcm, language = "zh")
        }.getOrNull()?.trim().orEmpty()
        if (text.length < 2) return
        _lastHeard.value = text
        val outcome = launcher.tryLaunch(text, requireWakePrefix = true)
        if (outcome != null) {
            Log.i(TAG, "Voice wake matched '$text' -> ${outcome.label} (${outcome.matchedBy}, ok=${outcome.launched})")
        }
    }

    private fun computeRms(buf: ShortArray, len: Int): Double {
        var sum = 0.0
        for (i in 0 until len) {
            val v = buf[i].toDouble()
            sum += v * v
        }
        return sqrt(sum / len.coerceAtLeast(1))
    }
}
