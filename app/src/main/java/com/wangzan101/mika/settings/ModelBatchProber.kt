package com.wangzan101.mika.settings

import android.os.SystemClock
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.KeyPoolManager
import com.wangzan101.mika.core.model.ModelError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/** 单个模型的可用性探测状态。 */
enum class BatchProbeStatus { Pending, Running, Ok, NoTools, Failed }

/** 批量模型探测中的一条记录(严格不包含 API Key / Token)。 */
data class ModelProbeItem(
    val providerId: String,
    val providerName: String,
    val modelId: String,
    val status: BatchProbeStatus = BatchProbeStatus.Pending,
    val latencyMs: Long? = null,
    val detail: String? = null,
) {
    val key: String get() = "$providerId::$modelId"
}

/** 批量探测整体进度快照。 */
data class BatchProbeState(
    val running: Boolean = false,
    val items: List<ModelProbeItem> = emptyList(),
) {
    val total: Int get() = items.size
    val okCount: Int get() = items.count { it.status == BatchProbeStatus.Ok }
    val noToolsCount: Int get() = items.count { it.status == BatchProbeStatus.NoTools }
    val failedCount: Int get() = items.count { it.status == BatchProbeStatus.Failed }
    val doneCount: Int get() = items.count { it.status == BatchProbeStatus.Ok || it.status == BatchProbeStatus.NoTools || it.status == BatchProbeStatus.Failed }
}

/** 单个候选模型的探测执行函数(便于单测注入)。 */
typealias SingleModelProbe = suspend (providerId: String, modelId: String) -> ProbeResult

/**
 * 一键并发探测所有(或指定服务商)模型的连通性、工具调用支持与耗时。
 * - 默认最大并发 4，单模型超时 12 秒，避免触发网关限流或长时间卡死。
 * - 探测通过后自动标记 [ProviderStore.markVerified]，绝不记录或输出任何密钥。
 */
class ModelBatchProber(
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val maxConcurrency: Int = DEFAULT_CONCURRENCY,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private val _state = MutableStateFlow(BatchProbeState())
    val state: StateFlow<BatchProbeState> = _state.asStateFlow()

    private var job: Job? = null

    fun cancel() {
        job?.cancel()
        job = null
        _state.update { s ->
            s.copy(
                running = false,
                items = s.items.map {
                    if (it.status == BatchProbeStatus.Running || it.status == BatchProbeStatus.Pending) {
                        it.copy(status = BatchProbeStatus.Failed, detail = "已取消")
                    } else it
                },
            )
        }
    }

    /** 收集所有已连接服务商的模型列表并立即并发测试；[onlyFailed] 为真时只重测失败项。 */
    fun start(
        scope: CoroutineScope,
        candidates: List<ModelProbeItem>,
        onlyFailed: Boolean = false,
        probe: SingleModelProbe,
        onVerified: (providerId: String, modelId: String) -> Unit = { _, _ -> },
    ) {
        job?.cancel()
        val initial = if (onlyFailed && _state.value.items.isNotEmpty()) {
            _state.value.items.map { item ->
                if (item.status == BatchProbeStatus.Failed) item.copy(status = BatchProbeStatus.Pending, latencyMs = null, detail = null)
                else item
            }
        } else {
            candidates.distinctBy { it.key }.map { it.copy(status = BatchProbeStatus.Pending, latencyMs = null, detail = null) }
        }
        val toRun = initial.filter { it.status == BatchProbeStatus.Pending }
        if (toRun.isEmpty()) {
            _state.value = BatchProbeState(running = false, items = initial)
            return
        }
        _state.value = BatchProbeState(running = true, items = initial)
        val sem = Semaphore(maxConcurrency.coerceAtLeast(1))
        job = scope.launch(io) {
            try {
                toRun.map { target ->
                    async {
                        sem.withPermit {
                            updateItem(target.key) { it.copy(status = BatchProbeStatus.Running, detail = null) }
                            val t0 = clockMs()
                            suspend fun runOnce(): ProbeResult? = try {
                                withTimeoutOrNull(timeoutMs) { probe(target.providerId, target.modelId) }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                ProbeResult.Failed(ModelError.BadResponse(e.message.orEmpty().take(80), e))
                            }
                            var res = runOnce()
                            // VPN / 中转站瞬时断连、502/503/504 或首次超时时清掉死连接池并重试一次，减少误报不可用
                            if (shouldRetryTransient(res)) {
                                runCatching { com.wangzan101.mika.core.net.NetProxy.shared.evictConnections() }
                                res = runOnce()
                            }
                            val dt = (clockMs() - t0).coerceAtLeast(1L)
                            when (res) {
                                null -> updateItem(target.key) {
                                    it.copy(status = BatchProbeStatus.Failed, latencyMs = dt, detail = "超时(${timeoutMs / 1000}s)")
                                }
                                ProbeResult.ToolCalled -> {
                                    runCatching { onVerified(target.providerId, target.modelId) }
                                    updateItem(target.key) {
                                        it.copy(status = BatchProbeStatus.Ok, latencyMs = dt, detail = "支持工具调用")
                                    }
                                }
                                ProbeResult.NoToolCall -> {
                                    runCatching { onVerified(target.providerId, target.modelId) }
                                    updateItem(target.key) {
                                        it.copy(status = BatchProbeStatus.NoTools, latencyMs = dt, detail = "可对话(未返回工具调用)")
                                    }
                                }
                                is ProbeResult.Failed -> updateItem(target.key) {
                                    it.copy(status = BatchProbeStatus.Failed, latencyMs = dt, detail = shortError(res.error))
                                }
                            }
                        }
                    }
                }.awaitAll()
            } finally {
                _state.update { it.copy(running = false) }
            }
        }
    }

    private fun updateItem(key: String, transform: (ModelProbeItem) -> ModelProbeItem) {
        _state.update { s ->
            s.copy(items = s.items.map { if (it.key == key) transform(it) else it })
        }
    }

    companion object {
        const val DEFAULT_CONCURRENCY = 3
        const val DEFAULT_TIMEOUT_MS = 25_000L

        /** 瞬时网络抖动、超时或上游网关 502/503/504 值得清连接池后重试一次，避免 VPN 下误判不可用。 */
        internal fun shouldRetryTransient(res: ProbeResult?): Boolean = when (res) {
            null -> true
            is ProbeResult.Failed -> when (val e = res.error) {
                is ModelError.Network -> true
                is ModelError.Server -> e.status in setOf(502, 503, 504)
                else -> false
            }
            else -> false
        }

        /** 从 [ProviderStore] 收集所有(或单个服务商)可探测模型，按服务商和模型名去重排序。 */
        fun collectCandidates(store: ProviderStore, providerIdFilter: String? = null): List<ModelProbeItem> {
            val providers = store.providers.value.filter { providerIdFilter == null || it.id == providerIdFilter }
            val configsByProvider = store.configs.value.groupBy { it.providerId }
            val out = ArrayList<ModelProbeItem>()
            for (p in providers) {
                val ids = LinkedHashSet<String>()
                configsByProvider[p.id].orEmpty().forEach { if (it.model.isNotBlank()) ids += it.model }
                p.models.orEmpty().forEach { if (it.id.isNotBlank()) ids += it.id }
                p.verifiedModels.forEach { if (it.isNotBlank()) ids += it }
                p.typedModels.forEach { if (it.isNotBlank()) ids += it }
                ids.forEach { mid ->
                    out += ModelProbeItem(
                        providerId = p.id,
                        providerName = p.name.ifBlank { p.kind.name },
                        modelId = mid,
                    )
                }
            }
            return out
        }

        /** 用 [ProviderStore] 真实执行单模型试调用（复用池化密钥/账号令牌与端点配置）。 */
        suspend fun probeWithStore(store: ProviderStore, providerId: String, modelId: String): ProbeResult {
            val p = store.provider(providerId) ?: return ProbeResult.Failed(ModelError.BadResponse("服务商不存在"))
            val token: String? = when (p.kind) {
                ProviderConfig.Kind.ChatGpt -> try {
                    store.tokensFor(p.id).get(fresh = false)
                } catch (e: ModelError) {
                    return ProbeResult.Failed(e)
                }
                ProviderConfig.Kind.Xai -> try {
                    store.accountTokensFor(p.id).get(fresh = false)
                } catch (e: ModelError) {
                    return ProbeResult.Failed(e)
                }
                else -> store.activeApiKey(p.id) ?: store.providerKey(p.id)?.let { KeyPoolManager.shared.parseKeys(it).firstOrNull() }
            }
            val listed = p.models.orEmpty().firstOrNull { it.id == modelId }
            val caps = listed?.let {
                Capabilities(
                    vision = it.vision ?: false,
                    toolCalls = it.toolCalls ?: true,
                    contextTokens = it.contextTokens ?: 128_000,
                    reasoning = it.reasoning ?: false,
                )
            } ?: Capabilities(vision = false, toolCalls = true, contextTokens = 128_000, reasoning = false)
            return store.probe(
                kind = p.kind,
                baseUrl = p.baseUrl,
                apiKey = token,
                sessionHeader = p.sessionHeader,
                model = modelId,
                endpoint = listed?.endpoint,
                caps = caps,
                providerId = p.id,
            )
        }

        internal fun shortError(e: ModelError): String = when (e) {
            is ModelError.Auth -> "鉴权失败(Key无效/无权限)"
            is ModelError.QuotaExceeded -> "额度不足/余额耗尽"
            is ModelError.RateLimited -> "触发限流(429)"
            is ModelError.ModelNotFound -> "模型不存在(404)"
            is ModelError.ModelNotAvailable -> "模型不可用"
            is ModelError.ToolsUnsupported -> "不支持工具调用"
            is ModelError.Server -> "服务端错误(${e.status})"
            is ModelError.Network -> "网络/超时异常"
            is ModelError.Proxy -> "代理连接失败"
            is ModelError.SignInExpired -> "账号登录已过期"
            is ModelError.BadResponse -> "响应异常:${e.message.orEmpty().take(40)}"
            else -> e.message?.take(48) ?: e.javaClass.simpleName
        }
    }
}
