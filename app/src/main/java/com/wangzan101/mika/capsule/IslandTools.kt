package com.wangzan101.mika.capsule

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.OverlayWindow
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.cloud.InputSelection
import com.wangzan101.mika.cloud.PlanPrivacy
import com.wangzan101.mika.cloud.PlanStatus
import com.wangzan101.mika.cloud.V33Visual
import com.wangzan101.mika.cloud.V33VisualPolicy
import com.wangzan101.mika.voice.LocalDictation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One secure window, one identity and at most one ephemeral user gesture.
 * No screenshots, transcripts, questions or answers go into task history. */
internal class IslandTools(
    private val app: MikaApp,
    private val service: ScreenAccessibility?,
    private val scope: CoroutineScope,
    private val card: () -> OverlayWindow?,
    private val valid: () -> Boolean,
    private val focus: (Boolean) -> Unit,
    private val picker: (Boolean) -> Unit,
    private val collapse: () -> Unit,
    private val seed: PlanStatus?,
) {
    private val owner = app.cloud.consentScope
    private val identity = app.cloud.screenIdentity()
    private val connection = service?.cloudConnection
    val plans get() = app.cloud.plans
    val ready get() = plans.nextTaskReady
    var voiceEnabled by mutableStateOf(IslandPreferences.voiceEnabled(app))
        private set
    var typing by mutableStateOf(false)
        private set
    var asking by mutableStateOf(false)
        private set
    var selecting by mutableStateOf(false)
        private set
    var preview by mutableStateOf<V33Visual.Result?>(null)
        private set
    var answer by mutableStateOf("")
        private set
    var notice by mutableStateOf("")
        private set
    var waiting by mutableStateOf(false)
        private set
    var listening by mutableStateOf(false)
        private set
    var releasing by mutableStateOf(false)
        private set
    var dictating by mutableStateOf(false)
        private set
    var transcript by mutableStateOf("")
        private set
    var waveform by mutableStateOf(emptyList<Float>())
        private set
    var selectionBounds: Rect? = null
        private set
    val active get() = typing || asking || listening
    private var sourceWindow: Int? = null
    private var questionSelection: InputSelection? = null
    private var questionJob: Job? = null
    private var timeout: Job? = null
    private var voiceJob: Job? = null
    private var recognizer: LocalDictation? = null
    private var questionEpoch = 0
    private var voiceEpoch = 0

    fun refreshVoice() {
        voiceEnabled = IslandPreferences.voiceEnabled(app)
        if (!voiceEnabled) cancelVoice()
    }

    private fun shellAlive(): Boolean =
        com.wangzan101.mika.cloud.V33PlanGesture.isShellAlive(app.phone.hub.shell.value)

    fun sameSession(): Boolean = owner == app.cloud.consentScope && identity === app.cloud.screenIdentity() &&
        if (service != null) connection === service.cloudConnection else shellAlive()

    fun validFor(status: PlanStatus?): Boolean = when {
        asking && questionSelection?.canStart(plans.selection.value) != true -> false
        owner == null || identity == null || (service != null && connection == null) || !sameSession() -> false
        seed == null -> !plans.busy && status?.running != true && status?.held != true && status?.state != "STOPPING"
        else -> seed.taskId == status?.taskId && status.scope == owner &&
            status.goalRevision == seed.goalRevision && status.paused && status.canResume
    }

    private fun live() = valid() && validFor(plans.progress.value) &&
        (!asking || !com.wangzan101.mika.cloud.SecondarySession.active.value) &&
        !app.appAccess.sensitiveUi && !app.phone.smsLogin.privateLoginActive &&
        (service == null || ScreenAccessibility.instance.value === service)

    private fun prepare(): Boolean {
        if (!valid() || owner == null || identity == null || (service != null && connection == null) || !sameSession() ||
            app.appAccess.sensitiveUi || app.phone.smsLogin.privateLoginActive) return false
        val state = plans.progress.value
        if (seed != null && state?.taskId == seed.taskId && state.goalRevision == seed.goalRevision &&
            state.running && !state.unresolved && state.resumeAllowed) plans.pause(seed.taskId)
        return live()
    }

    fun startTyping() {
        if (seed == null && !active && prepare()) {
            typing = true
            notice = ""
            focus(true)
        } else notice = "请先回 Mika 确认连接。"
    }

    fun start(text: String): Boolean = seed == null && live() && plans.startFromIsland(text)

    fun startNext() {
        if (!valid() || owner == null || !sameSession() || !plans.startNextTask())
            notice = "下一件任务已过期或暂不可用。"
    }

    // Bind exactly one underlying app window at the touch, not whatever is
    // foreground after the keyboard retracts. No title, controls or text here.
    @Suppress("DEPRECATION")
    private fun applicationWindow(): Int? {
        val svc = service ?: return 0
        return runCatching {
            val windows = svc.windowsOn(Display.DEFAULT_DISPLAY)
            try {
                windows.singleOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }?.id
            } finally {
                if (Build.VERSION.SDK_INT < 33) windows.forEach { it.recycle() }
            }
        }.getOrNull()
    }

    private fun sameWindow(id: Int) = live() && (service == null || applicationWindow() == id)

    fun beginQuestion(region: Boolean) {
        if (service == null) {
            notice = "零无障碍副屏模式暂不支持框选问屏，可直接点文字或语音沟通。"
            return
        }
        if (com.wangzan101.mika.cloud.SecondarySession.active.value) {
            notice = "先切回主屏，再选择要提问的画面。"
            return
        }
        if (active && !typing) return
        val selection = plans.selection.value
        if (!selection.mode.permitsDevice) { notice = "仅对话模式不读取屏幕。"; return }
        if (!prepare()) { notice = "请先回 Mika 确认连接。"; return }
        ControlBorder.retireForLegacyCapture()
        val id = applicationWindow()
        focus(false)
        typing = false
        notice = ""
        questionSelection = selection
        asking = true
        if (id == null) { fail("CAPTURE_UNCERTAIN"); return }
        sourceWindow = id
        val epoch = ++questionEpoch
        timeout = scope.launch {
            // A mode change also retires the in-flight crop, frame and answer.
            // Object identity closes the Auto → Talk → Auto race.
            withTimeoutOrNull(V33VisualPolicy.PREVIEW_LIFETIME_MS) {
                plans.selection.first { it !== selection }
            }
            if (epoch == questionEpoch) collapse()
        }
        if (region) {
            val area = service.overlays().islandArea().safe
            selectionBounds = Rect(area.insetLeft, area.insetTop, area.width - area.insetRight, area.height - area.insetBottom)
            selecting = true
            picker(true)
        } else capture(id, null)
    }

    fun select(box: Rect) {
        if (!selecting) return
        val id = sourceWindow ?: return
        val allowed = selectionBounds ?: return
        if (!allowed.contains(box) || box.width() < 24 || box.height() < 24) {
            notice = "请拖出稍大一点的区域。"
            return
        }
        selecting = false
        picker(false)
        if (!sameWindow(id)) { fail("WINDOW_CHANGED"); return }
        capture(id, Rect(box))
    }

    private fun fail(code: String) {
        preview?.close()
        preview = null
        waiting = false
        focus(false)
        notice = when (code) {
            "PROTECTED_SCREEN", "SECURE_WINDOW", "STOP_PRIVATE_SURFACE" -> "受保护的页面，无法提问。"
            "OCR_UNAVAILABLE" -> "本机离线识别暂不可用。"
            "OCR_EMPTY" -> "没有识别到可安全使用的文字，请重新框选。"
            "WINDOW_CHANGED" -> "原页面已变化，请重新选择。"
            "ANSWER" -> "暂时未收到回答，请稍后重试。"
            else -> "无法确认页面安全，未发送。请回到单个应用后再试。"
        }
    }

    // Restore the secure card even on cancellation. Never leave an invisible
    // touch trap. The operation itself retains its original, cancellable job.
    private suspend fun <T> behindCard(overlay: OverlayWindow, body: suspend () -> T): T {
        val job = kotlin.coroutines.coroutineContext
        return withContext(NonCancellable) {
            overlay.setTouchable(false)
            try {
                overlay.hiddenWhile { withContext(job) { body() } }
            } finally {
                if (overlay === card()) overlay.setTouchable(true)
            }
        }
    }

    private fun capture(id: Int, box: Rect?) {
        val svc = service ?: return
        val overlay = card() ?: return
        val epoch = questionEpoch
        waiting = true
        notice = ""
        questionJob = scope.launch {
            var owned: V33Visual.Result? = null
            fun leased() = epoch == questionEpoch && asking && live() && overlay === card()
            try {
                delay(300)
                if (!leased() || !sameWindow(id)) { if (leased()) fail("WINDOW_CHANGED"); return@launch }
                behindCard(overlay) {
                    if (leased()) owned = V33Visual.capture(
                        svc, expectedWindow = id, crop = box, wantImage = true, leaseValid = ::leased,
                    )
                }
                if (!leased()) return@launch
                val result = owned
                if (result == null || result.status != "OK" || result.image == null && result.lines.isEmpty()) {
                    fail(result?.status ?: "CAPTURE_UNCERTAIN")
                    return@launch
                }
                if (!sameWindow(id)) { fail("WINDOW_CHANGED"); return@launch }
                preview = result
                owned = null
                waiting = false
                focus(true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (leased()) fail("CAPTURE_UNCERTAIN")
            } finally {
                owned?.close()
            }
        }
    }

    fun submitQuestion(question: String): Boolean {
        val svc = service ?: return false
        val selection = questionSelection ?: return false
        val result = preview ?: return false
        val id = sourceWindow ?: return false
        val overlay = card() ?: return false
        if (waiting || listening || !asking || !live() || !PlanPrivacy.validGoal(question) ||
            question.codePointCount(0, question.length) > 320) return false
        val epoch = questionEpoch
        waiting = true
        preview = null // ownership transfers to this coroutine until close, including cancellation
        focus(false)
        questionJob = scope.launch {
            fun leased() = epoch == questionEpoch && asking && live() && card() === overlay
            try {
                delay(300)
                // Keep the same mask and underlying window through the final
                // network-bound freshness checks, including any OCR fallback.
                var current = false
                val response = behindCard(overlay) {
                    if (!leased() || !sameWindow(id)) return@behindCard null
                    val checked = V33Visual.refreshPreview(svc, result, ::leased) ?: return@behindCard null
                    try {
                        current = leased() && V33Visual.current(svc, checked, ::leased)
                        if (!current) null else app.cloud.askScreen(question, checked, selection)
                    } finally {
                        checked.close()
                    }
                }
                if (!leased()) return@launch
                if (!current || !sameWindow(id)) { fail("WINDOW_CHANGED"); return@launch }
                if (response.isNullOrBlank()) fail("ANSWER")
                else { answer = response; waiting = false }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (leased()) fail("ANSWER")
            } finally {
                result.close()
            }
        }
        return true
    }

    /** Header: release the final on-device transcript to the current task, or
     * to a new main-screen task when idle. Inline mic: fill a draft only. */
    fun beginVoice(insert: ((String) -> Unit)? = null) {
        if (!voiceEnabled || listening || waiting || selecting || insert == null && (typing || asking)) return
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            notice = "请在 Mika 主屏允许麦克风，或直接打字。"
            return
        }
        if (!prepare()) { notice = "请先回 Mika 确认连接。"; return }
        val id = applicationWindow() ?: run { notice = "当前页面无法安全听写。"; return }
        if (asking && id != sourceWindow) { fail("WINDOW_CHANGED"); return }
        val selection = plans.selection.value
        val epoch = ++voiceEpoch
        notice = ""
        dictating = insert != null
        listening = true
        focus(false)
        val svc = service
        fun eligible() = voiceEpoch == epoch && listening && voiceEnabled && selection === plans.selection.value && sameWindow(id) &&
            (svc == null || runCatching { V33Visual.safeForVoice(svc) }.getOrDefault(false))
        fun refuse(message: String) {
            if (epoch != voiceEpoch) return
            cancelVoice()
            notice = message
        }
        voiceJob = scope.launch {
            if (insert != null) delay(280) else delay(70)
            if (!eligible()) { refuse("当前页面无法安全听写。"); return@launch }
            val listener = LocalDictation(
                app, finalOnly = true,
                onError = { refuse("本机离线听写未完成，请重试或打字。") },
                onLevel = { if (epoch == voiceEpoch) waveform = waveform.takeLast(3) + it },
                onPartial = { value ->
                    if (epoch == voiceEpoch) transcript = value.takeIf(PlanPrivacy::validGoal).orEmpty()
                },
                onResult = { text ->
                    if (!releasing || !eligible() || !PlanPrivacy.validGoal(text)) {
                        refuse("未发送，请检查当前页面或使用文字输入。")
                    } else {
                        cancelVoice()
                        when {
                            insert != null -> { focus(true); insert(text) }
                            seed == null -> if (!start(text)) notice = "未发送，请回 Mika 确认连接。"
                            plans.amend(seed.taskId, text) -> collapse()
                            else -> notice = "当前任务已变化，未发送。"
                        }
                    }
                },
            )
            recognizer = listener
            if (!listener.start()) return@launch
            while (voiceEpoch == epoch) {
                delay(350)
                if (!eligible()) { refuse("页面已变化，听写已取消。"); break }
            }
        }
    }

    fun endVoice(send: Boolean) {
        if (!listening || releasing) return
        val active = recognizer
        if (!send || active == null) { cancelVoice(); return }
        releasing = true
        active.finish()
    }

    fun cancelVoice() {
        ++voiceEpoch
        voiceJob?.cancel()
        voiceJob = null
        recognizer?.close()
        recognizer = null
        transcript = ""
        waveform = emptyList()
        listening = false
        releasing = false
        dictating = false
    }

    fun reset() {
        ++questionEpoch
        timeout?.cancel()
        timeout = null
        questionJob?.cancel()
        questionJob = null
        cancelVoice()
        if (selecting) { selecting = false; picker(false) }
        preview?.close()
        preview = null
        asking = false
        typing = false
        selectionBounds = null
        sourceWindow = null
        questionSelection = null
        notice = ""
        answer = ""
        waiting = false
    }
}
