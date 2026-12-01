package com.wangzan101.mika.wechat

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import com.wangzan101.mika.BuildConfig
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.chat.ConversationSummary
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.core.action.ConfirmChoice
import com.wangzan101.mika.core.net.NetProxy
import com.wangzan101.mika.core.run.ChannelCommands
import com.wangzan101.mika.core.run.ChannelGateway
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.MemoryOwnerIdentity
import com.wangzan101.mika.core.run.RunId
import com.wangzan101.mika.core.cap.wechat.WechatAccount
import com.wangzan101.mika.core.cap.wechat.WechatApi
import com.wangzan101.mika.core.cap.wechat.WechatHttpException
import com.wangzan101.mika.core.cap.wechat.WechatQrStart
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.task.TaskService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import kotlin.math.min

sealed interface WechatConnectionState {
    data object Off : WechatConnectionState
    data object NeedsBinding : WechatConnectionState
    data object Connecting : WechatConnectionState
    data object Connected : WechatConnectionState
    data class Failed(val message: String) : WechatConnectionState
}

/** 单账号、私聊文字和图片的微信运行时。监听存活由独立前台服务负责，任务仍只进 TaskService。 */
class WechatRuntime(
    private val context: Context,
    val store: WechatStore,
    client: OkHttpClient? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = client ?: NetProxy.shared.client(OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).writeTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS))
    private val api = WechatApi(http, BuildConfig.VERSION_NAME)
    private val owners = MemoryOwnerIdentity()
    private val app get() = context.applicationContext as MikaApp
    private val gateway = ChannelGateway(owners,
        { threadId -> app.taskState.run(threadId)?.activeAsk },
        object : ChannelGateway.Route {
            override suspend fun newTask(peer: ChannelPeer, messageId: String, text: String) =
                TaskService.startChannel(context, peer, messageId, text)

            override suspend fun paused(peer: ChannelPeer, messageId: String) =
                com.wangzan101.mika.task.replyPaused(app.outbox, channel, peer, messageId)

            override suspend fun answer(threadId: String, askId: String, text: String): Boolean =
                app.taskState.run(threadId)?.answerFromChannel(text, askId) == true

            override suspend fun confirm(threadId: String, askId: String, choice: ConfirmChoice) = false
            override suspend fun stop(runId: RunId) = TaskService.cancel(context, runId.value)
            override suspend fun stopThread(peer: ChannelPeer, messageId: String, text: String) =
                com.wangzan101.mika.task.replyStopped(app.outbox, channel, peer, messageId,
                    TaskService.stopChannelThread(context, peer))
            override suspend fun sessionCommand(peer: ChannelPeer, messageId: String, text: String): Boolean =
                handleSessionCommand(peer, messageId, text)
            override suspend fun cancelAsk(threadId: String) {
                val run = app.taskState.run(threadId) ?: return
                run.activeAsk?.askId?.let(run::cancelAsk)
            }
        }, com.wangzan101.mika.settings.MikaPause.get(context))

    val channel = WechatChannel(store, api,
        activeAsk = { threadId -> app.taskState.run(threadId)?.activeAsk },
        imageFiles = androidWechatImages(context, api),
        imageFailureText = { tr(R.string.wechat_image_receive_failed) },
        reportImageFailure = ::reportImageFailure)

    private suspend fun reportImageFailure(peer: ChannelPeer, notice: Delivery.Notice) {
        app.outbox.deliver(channel, peer, notice)
    }
    private var registration: AutoCloseable? = null
    private var monitor: Job? = null
    private val network = WechatNetwork(context) { restartMonitor() }
    private val _state = MutableStateFlow<WechatConnectionState>(
        if (store.account() == null) WechatConnectionState.NeedsBinding else WechatConnectionState.Off)
    val state: StateFlow<WechatConnectionState> = _state.asStateFlow()
    val allowUnlock: StateFlow<Boolean> = store.allowUnlock
    val activeThreadId: StateFlow<String?> = store.activeThreadId

    fun listConversations(): List<ConversationSummary> {
        val convStore = ConversationStore.shared(context)
        return runCatching {
            convStore.list(includeArchived = false).filter { convStore.deskParent(it.id) == null }
        }.getOrDefault(emptyList())
    }

    /** 正在跑任务（或其前台子任务正在跑）的顶层会话编号集合。 */
    fun activeRunningConversations(): Set<String> {
        val convStore = ConversationStore.shared(context)
        return runCatching {
            app.taskState.runs.value.mapNotNull { run ->
                convStore.deskParent(run.conversationId) ?: run.conversationId
            }.toSet()
        }.getOrDefault(emptySet())
    }

    fun selectConversation(conversationId: String): Boolean = store.setThread(conversationId)

    fun createNewConversation(): String? = store.createNewThread()

    private suspend fun handleSessionCommand(peer: ChannelPeer, messageId: String, text: String): Boolean {
        val conversations = withContext(Dispatchers.IO) { listConversations() }
        val running = withContext(Dispatchers.IO) { activeRunningConversations() }
        val currentId = store.currentThreadId() ?: peer.threadId
        val reply = when {
            ChannelCommands.isListSessions(text) -> {
                if (conversations.isEmpty()) {
                    "当前暂无历史会话，可直接发送消息开始新对话，或发送 /新会话 创建独立会话。"
                } else {
                    val top = conversations.take(10)
                    val lines = top.mapIndexed { idx, summary ->
                        val title = summary.title.ifBlank { "未命名会话" }
                        val tags = buildList {
                            if (summary.id == currentId) add("当前")
                            if (summary.id in running) add("运行中")
                        }
                        val suffix = if (tags.isEmpty()) "" else " [${tags.joinToString(" · ")}]"
                        "${idx + 1}. $title$suffix"
                    }
                    "可选会话列表：\n${lines.joinToString("\n")}\n\n发送 /切换 编号（或关键词）切换会话\n发送 /新会话 创建并切换新会话"
                }
            }
            ChannelCommands.isNewSession(text) -> {
                val created = withContext(Dispatchers.IO) { createNewConversation() }
                if (created != null) "已新建并切换到独立微信会话，后续消息将进入新会话。"
                else "新建会话失败，请先确认微信已绑定。"
            }
            else -> {
                val target = ChannelCommands.switchTarget(text) ?: return false
                val matched = resolveTargetConversation(target, conversations)
                if (matched == null) {
                    "未找到匹配「$target」的会话，请先发送 /会话 查看编号列表。"
                } else {
                    withContext(Dispatchers.IO) { selectConversation(matched.id) }
                    val title = matched.title.ifBlank { "未命名会话" }
                    val runHint = if (matched.id in running) "\n该会话当前有任务运行中，你发的新消息会按最新指令立即改道。" else ""
                    "已切换到会话：「$title」$runHint"
                }
            }
        }
        app.outbox.deliver(channel, peer, Delivery.Notice("session:$messageId", peer.threadId, reply))
        return true
    }

    private fun resolveTargetConversation(query: String, list: List<ConversationSummary>): ConversationSummary? {
        val index = query.toIntOrNull()
        if (index != null && index in 1..list.size) return list[index - 1]
        val lower = query.lowercase()
        return list.firstOrNull { it.id.equals(query, ignoreCase = true) }
            ?: list.firstOrNull { it.title.lowercase().contains(lower) }
    }

    fun channelFor(id: String) = channel.takeIf { id == WechatChannel.ID }
    fun acknowledge(messageId: String) = store.acknowledge(messageId)

    @Synchronized fun sync(): Boolean {
        if (FeatureFlags.get(context).quitRequested()) return false
        val account = store.account()
        if (!store.enabled() || account == null) {
            _state.value = WechatConnectionState.NeedsBinding.takeIf { account == null } ?: WechatConnectionState.Off
            return false
        }
        if (registration == null) {
            owners.bind(ChannelPeer(WechatChannel.ID, account.ownerId, ""))
            registration = gateway.start(channel)
        }
        network.start()
        if (monitor?.isActive != true) {
            _state.value = WechatConnectionState.Connecting
            monitor = scope.launch { monitorLoop() }
        }
        return true
    }

    @Synchronized fun stop() {
        monitor?.cancel()
        monitor = null
        registration?.close()
        registration = null
        network.stop()
        _state.value = if (store.account() == null) WechatConnectionState.NeedsBinding else WechatConnectionState.Off
    }

    fun ensureRunning() {
        if (FeatureFlags.get(context).quitRequested() || !store.enabled() || store.account() == null) return
        _state.value = WechatConnectionState.Connecting
        runCatching { context.startForegroundService(Intent(context, WechatService::class.java)) }
            .onFailure { _state.value = WechatConnectionState.Failed(it.message ?: it::class.simpleName.orEmpty()) }
    }

    fun setEnabled(enabled: Boolean) {
        if (enabled) check(store.account() != null) { "Bind WeChat before enabling it" }
        store.setEnabled(enabled)
        if (enabled) ensureRunning() else {
            context.stopService(Intent(context, WechatService::class.java))
            stop()
        }
    }

    fun setUnlockAllowed(allowed: Boolean) = store.setUnlockAllowed(allowed)

    suspend fun startLogin(): WechatQrStart = withContext(Dispatchers.IO) { api.startLogin() }

    /** 调用方取消时只停止本次扫码等待，不影响已绑定账号的监听。 */
    suspend fun awaitLogin(qrcode: String): WechatAccount? {
        require(qrcode.isNotBlank()) { "Missing QR code key" }
        while (currentCoroutineContext().isActive) {
            val status = withContext(Dispatchers.IO) { api.pollLogin(qrcode) }
            status.account()?.let { account ->
                store.account()?.let { old -> owners.unbind(ChannelPeer(WechatChannel.ID, old.ownerId, "")) }
                store.saveAccount(account)
                store.setEnabled(true)
                owners.bind(ChannelPeer(WechatChannel.ID, account.ownerId, ""))
                // 旧账号的长轮询必须在这里取消；新请求从已清空的账号游标开始。
                restartMonitor()
                ensureRunning()
                return account
            }
            if (status.status == "expired") return null
            if (status.status == "confirmed") throw IllegalStateException("Incomplete confirmed login response")
            if (status.status != "wait") delay(1_000)
        }
        return null
    }

    fun unbind() {
        context.stopService(Intent(context, WechatService::class.java))
        store.account()?.let { old -> owners.unbind(ChannelPeer(WechatChannel.ID, old.ownerId, "")) }
        stop()
        store.clear()
        _state.value = WechatConnectionState.NeedsBinding
    }

    @Synchronized private fun restartMonitor() {
        if (registration == null || !store.enabled()) return
        monitor?.cancel()
        monitor = scope.launch { monitorLoop() }
    }

    private suspend fun monitorLoop() {
        var failures = 0
        while (currentCoroutineContext().isActive && store.enabled()) {
            try {
                channel.pollOnce()
                failures = 0
                _state.value = WechatConnectionState.Connected
            } catch (e: CancellationException) {
                throw e
            } catch (e: WechatHttpException) {
                if (e.httpCode == 401 || e.httpCode == 403) {
                    store.setEnabled(false)
                    _state.value = WechatConnectionState.NeedsBinding
                    context.stopService(Intent(context, WechatService::class.java))
                    return
                }
                failures++
                _state.value = WechatConnectionState.Failed(e.message.orEmpty())
                delay(backoff(failures))
            } catch (e: Exception) {
                failures++
                Log.w(TAG, "WeChat polling failed", e)
                _state.value = WechatConnectionState.Failed(e.message ?: e::class.simpleName.orEmpty())
                delay(backoff(failures))
            }
        }
    }

    private fun backoff(failures: Int) = min(30_000L, 1_000L * (1L shl (failures - 1).coerceAtMost(5)))

    companion object { private const val TAG = "MikaWechat" }
}

private class WechatNetwork(context: Context, private val changed: () -> Unit) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private var started = false
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = changed()
        override fun onLost(network: Network) = changed()
    }

    @Synchronized fun start() {
        if (started) return
        runCatching { manager.registerDefaultNetworkCallback(callback) }.onSuccess { started = true }
    }

    @Synchronized fun stop() {
        if (!started) return
        runCatching { manager.unregisterNetworkCallback(callback) }
        started = false
    }
}
