package com.wangzan101.mika.settings

import com.wangzan101.mika.core.model.ListedModel
import com.wangzan101.mika.core.model.ModelListResult
import kotlinx.coroutines.CancellationException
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
import kotlinx.coroutines.withContext

enum class ProviderScanPhase {
    Pending,
    Scanning,
    Done,
    Failed,
}

data class ProviderScanSummary(
    val providerId: String,
    val providerName: String,
    val phase: ProviderScanPhase = ProviderScanPhase.Pending,
    val discoveredCount: Int = 0,
    val newCount: Int = 0,
    val error: String? = null,
    val isCustomNew: Boolean = false,
)

data class DiscoveredModelItem(
    val providerId: String,
    val providerName: String,
    val model: ListedModel,
    val isNew: Boolean,
    val likelyChat: Boolean,
    val selected: Boolean = true,
) {
    val key: String get() = "$providerId::${model.id}"
}

data class PendingCustomApi(
    val tempId: String,
    val name: String,
    val kind: ProviderConfig.Kind,
    val baseUrl: String,
    val apiKey: String,
)

data class ModelImportSummary(
    val providerCount: Int,
    val importedCount: Int,
    val newlyAddedCount: Int,
    val firstProviderId: String?,
)

data class ApiBatchScanState(
    val scanning: Boolean = false,
    val providers: List<ProviderScanSummary> = emptyList(),
    val items: List<DiscoveredModelItem> = emptyList(),
    val customApi: PendingCustomApi? = null,
    val lastImport: ModelImportSummary? = null,
    val error: String? = null,
) {
    val totalDiscovered: Int get() = items.size
    val totalNew: Int get() = items.count { it.isNew }
    val selectedCount: Int get() = items.count { it.selected }
    val doneProviders: Int get() = providers.count { it.phase == ProviderScanPhase.Done || it.phase == ProviderScanPhase.Failed }
}

/**
 * 一键扫描并批量导入 API 拥有的全部模型：
 * - 支持一键并发扫描已配置的全部（或单个）API 服务商的 `/models` 目录；
 * - 支持直接粘贴新 API Base URL + API Key 扫描并一键新建服务商 + 导入全部模型；
 * - 合并导入时保留已有的手填模型与已验证标记，按模型 ID 去重并保留完整能力元数据。
 */
class ApiModelScanner(
    private val maxConcurrency: Int = 4,
) {
    private val _state = MutableStateFlow(ApiBatchScanState())
    val state: StateFlow<ApiBatchScanState> = _state.asStateFlow()
    private var job: Job? = null

    fun scanConfiguredProviders(
        scope: CoroutineScope,
        store: ProviderStore,
        providerIdFilter: String? = null,
        lister: suspend (Provider) -> ModelListResult = { p -> store.listModels(p) },
    ) {
        job?.cancel()
        val targets = store.providers.value.filter { providerIdFilter == null || it.id == providerIdFilter }
        if (targets.isEmpty()) {
            _state.value = ApiBatchScanState(
                scanning = false,
                error = "当前暂无已配置的 API 服务商，可点击下方「扫描新 API」直接输入地址和 Key 导入。",
            )
            return
        }
        val initialSummaries = targets.map { p ->
            ProviderScanSummary(
                providerId = p.id,
                providerName = providerLabel(p),
                phase = ProviderScanPhase.Pending,
            )
        }
        _state.value = ApiBatchScanState(
            scanning = true,
            providers = initialSummaries,
            items = emptyList(),
            customApi = null,
            lastImport = null,
            error = null,
        )
        val sem = Semaphore(maxConcurrency.coerceAtLeast(1))
        job = scope.launch(Dispatchers.IO) {
            try {
                targets.map { p ->
                    async {
                        sem.withPermit {
                            val label = providerLabel(p)
                            updateProviderSummary(p.id) { it.copy(phase = ProviderScanPhase.Scanning, error = null) }
                            val result = try {
                                lister(p)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                ModelListResult.Failed(
                                    com.wangzan101.mika.core.model.ListFailure.Network,
                                    e.message.orEmpty().take(120),
                                )
                            }
                            when (result) {
                                is ModelListResult.Ok -> {
                                    val existingIds = p.models.orEmpty().map { it.id }.toSet()
                                    val distinct = result.models.filter { it.id.isNotBlank() }.distinctBy { it.id }
                                    val entries = distinct.map { m ->
                                        DiscoveredModelItem(
                                            providerId = p.id,
                                            providerName = label,
                                            model = m,
                                            isNew = m.id !in existingIds,
                                            likelyChat = isLikelyChatModel(m),
                                            selected = true,
                                        )
                                    }
                                    val newCount = entries.count { it.isNew }
                                    updateProviderSummary(p.id) {
                                        it.copy(
                                            phase = ProviderScanPhase.Done,
                                            discoveredCount = entries.size,
                                            newCount = newCount,
                                            error = null,
                                        )
                                    }
                                    appendItems(p.id, entries)
                                }
                                is ModelListResult.Failed -> {
                                    updateProviderSummary(p.id) {
                                        it.copy(phase = ProviderScanPhase.Failed, error = result.message)
                                    }
                                }
                            }
                        }
                    }
                }.awaitAll()
            } finally {
                _state.update { it.copy(scanning = false) }
            }
        }
    }

    fun scanCustomApi(
        scope: CoroutineScope,
        store: ProviderStore,
        name: String,
        kind: ProviderConfig.Kind,
        baseUrl: String,
        apiKey: String,
        lister: suspend (ProviderConfig.Kind, String, String?) -> ModelListResult = { k, u, key ->
            store.listModels(k, u, key)
        },
    ) {
        val cleanUrl = baseUrl.trim()
        val cleanKey = apiKey.trim()
        if (cleanUrl.isBlank()) {
            _state.update { it.copy(error = "请先填写 API 地址（例如 https://api.example.com/v1）") }
            return
        }
        val cleanName = name.trim().ifBlank { deriveProviderName(cleanUrl, kind) }
        val tempId = CUSTOM_PROVIDER_TEMP_ID
        val custom = PendingCustomApi(tempId, cleanName, kind, cleanUrl, cleanKey)
        job?.cancel()
        _state.value = ApiBatchScanState(
            scanning = true,
            providers = listOf(
                ProviderScanSummary(
                    providerId = tempId,
                    providerName = cleanName,
                    phase = ProviderScanPhase.Scanning,
                    isCustomNew = true,
                ),
            ),
            items = emptyList(),
            customApi = custom,
            lastImport = null,
            error = null,
        )
        job = scope.launch(Dispatchers.IO) {
            try {
                var effectiveUrl = cleanUrl
                var result = try {
                    lister(kind, effectiveUrl, cleanKey.ifEmpty { null })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ModelListResult.Failed(
                        com.wangzan101.mika.core.model.ListFailure.Network,
                        e.message.orEmpty().take(120),
                    )
                }
                // 自定义 OpenAI 兼容地址未带 /v1 时自动回退补齐 /v1 重试，并保留可用的地址用于后续导入
                val trimmed = effectiveUrl.trimEnd('/')
                if (kind == ProviderConfig.Kind.OpenAiCompat &&
                    result is ModelListResult.Failed &&
                    (result.reason == com.wangzan101.mika.core.model.ListFailure.NotSupported ||
                        result.reason == com.wangzan101.mika.core.model.ListFailure.BadResponse) &&
                    !trimmed.endsWith("/v1", ignoreCase = true)
                ) {
                    val v1Url = "$trimmed/v1"
                    val fallback = runCatching { lister(kind, v1Url, cleanKey.ifEmpty { null }) }.getOrNull()
                    if (fallback is ModelListResult.Ok) {
                        effectiveUrl = v1Url
                        result = fallback
                        _state.update { s -> s.copy(customApi = s.customApi?.copy(baseUrl = v1Url)) }
                    }
                }
                when (result) {
                    is ModelListResult.Ok -> {
                        val distinct = result.models.filter { it.id.isNotBlank() }.distinctBy { it.id }
                        val entries = distinct.map { m ->
                            DiscoveredModelItem(
                                providerId = tempId,
                                providerName = cleanName,
                                model = m,
                                isNew = true,
                                likelyChat = isLikelyChatModel(m),
                                selected = true,
                            )
                        }
                        updateProviderSummary(tempId) {
                            it.copy(
                                phase = ProviderScanPhase.Done,
                                discoveredCount = entries.size,
                                newCount = entries.size,
                                error = null,
                            )
                        }
                        appendItems(tempId, entries)
                    }
                    is ModelListResult.Failed -> {
                        updateProviderSummary(tempId) {
                            it.copy(phase = ProviderScanPhase.Failed, error = result.message)
                        }
                        _state.update { it.copy(error = result.message) }
                    }
                }
            } finally {
                _state.update { it.copy(scanning = false) }
            }
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
        _state.update { it.copy(scanning = false) }
    }

    fun toggleSelection(key: String) {
        _state.update { s ->
            s.copy(items = s.items.map { if (it.key == key) it.copy(selected = !it.selected) else it })
        }
    }

    fun setSelectionForKeys(keys: Set<String>, selected: Boolean) {
        if (keys.isEmpty()) return
        _state.update { s ->
            s.copy(items = s.items.map { if (it.key in keys) it.copy(selected = selected) else it })
        }
    }

    fun selectOnlyChat(visibleKeys: Set<String>) {
        if (visibleKeys.isEmpty()) return
        _state.update { s ->
            s.copy(items = s.items.map { if (it.key in visibleKeys) it.copy(selected = it.likelyChat) else it })
        }
    }

    /**
     * 将全部已勾选的扫描模型一键写入 [ProviderStore]。
     * 若来自「扫描新 API」，则先新建/更新服务商并保存 API Key 与全部勾选模型。
     */
    suspend fun importSelected(store: ProviderStore): ModelImportSummary = withContext(Dispatchers.IO) {
        val snapshot = _state.value
        val picked = snapshot.items.filter { it.selected }
        if (picked.isEmpty()) {
            val empty = ModelImportSummary(0, 0, 0, null)
            _state.update { it.copy(lastImport = empty) }
            return@withContext empty
        }
        var providerCount = 0
        var importedCount = 0
        var newlyAddedCount = 0
        var firstProviderId: String? = null

        val grouped = picked.groupBy { it.providerId }
        val custom = snapshot.customApi
        for ((pid, entries) in grouped) {
            val modelsToImport = entries.map { it.model }
            if (custom != null && pid == custom.tempId) {
                val saved = store.connect(
                    name = custom.name,
                    kind = custom.kind,
                    baseUrl = custom.baseUrl,
                    apiKey = custom.apiKey.ifEmpty { null },
                    models = modelsToImport,
                )
                providerCount++
                importedCount += modelsToImport.size
                newlyAddedCount += modelsToImport.size
                if (firstProviderId == null) firstProviderId = saved.id
            } else {
                val existing = store.provider(pid) ?: continue
                val (merged, added) = mergeImportedModels(existing.models.orEmpty(), modelsToImport)
                store.rememberModels(pid, merged)
                providerCount++
                importedCount += modelsToImport.size
                newlyAddedCount += added
                if (firstProviderId == null) firstProviderId = pid
            }
        }
        val summary = ModelImportSummary(
            providerCount = providerCount,
            importedCount = importedCount,
            newlyAddedCount = newlyAddedCount,
            firstProviderId = firstProviderId,
        )
        _state.update { s ->
            s.copy(
                lastImport = summary,
                items = s.items.map { if (it.selected) it.copy(isNew = false) else it },
                customApi = null,
            )
        }
        summary
    }

    private fun updateProviderSummary(providerId: String, change: (ProviderScanSummary) -> ProviderScanSummary) {
        _state.update { s ->
            s.copy(providers = s.providers.map { if (it.providerId == providerId) change(it) else it })
        }
    }

    private fun appendItems(providerId: String, newEntries: List<DiscoveredModelItem>) {
        _state.update { s ->
            val kept = s.items.filterNot { it.providerId == providerId }
            s.copy(items = kept + newEntries)
        }
    }

    companion object {
        const val CUSTOM_PROVIDER_TEMP_ID = "__custom_scan_api__"

        fun providerLabel(p: Provider): String =
            p.nickname?.takeIf { it.isNotBlank() } ?: p.name.ifBlank { p.id }

        private val NON_CHAT_PATTERNS = listOf(
            "embedding", "embed-", "bge-", "text-embedding",
            "whisper", "tts-", "speech", "audio-transcri",
            "dall-e", "imagen", "flux", "stable-diffusion", "midjourney",
            "rerank", "moderation", "omni-moderation", "sora", "veo",
        )

        /** 启发式判断扫描出的模型是否属于对话/推理模型（供「仅选对话模型」快捷筛选使用，绝不阻止用户全选导入）。 */
        fun isLikelyChatModel(model: ListedModel): Boolean {
            if (model.chat == false) return false
            if (model.chat == true) return true
            val id = model.id.lowercase()
            return NON_CHAT_PATTERNS.none { it in id }
        }

        /**
         * 合并已有模型列表与本次扫描选中的模型列表：
         * - 同一 model id 优先使用本次最新扫描到的元数据；
         * - 保留旧列表中本次未覆盖到的历史模型（避免漏选导致原有用着的模型消失）；
         * - 返回 (合并后的去重列表, 本次真正新增的模型数量)。
         */
        fun mergeImportedModels(
            existing: List<ListedModel>,
            imported: List<ListedModel>,
        ): Pair<List<ListedModel>, Int> {
            val existingIds = existing.map { it.id }.toSet()
            val byId = LinkedHashMap<String, ListedModel>()
            for (m in existing) {
                if (m.id.isNotBlank()) byId[m.id] = m
            }
            var newlyAdded = 0
            for (m in imported) {
                if (m.id.isBlank()) continue
                if (m.id !in existingIds && m.id !in byId) newlyAdded++
                byId[m.id] = m
            }
            return byId.values.toList() to newlyAdded
        }

        /** 根据 URL 自动推导一个干净的默认服务商名称。 */
        fun deriveProviderName(baseUrl: String, kind: ProviderConfig.Kind): String {
            val preset = ProviderPresets.forBaseUrl(baseUrl)
            if (preset != null) return preset.label
            val host = runCatching {
                val cleaned = baseUrl.trim().removePrefix("https://").removePrefix("http://")
                cleaned.substringBefore('/').substringBefore(':').removePrefix("api.")
            }.getOrNull().orEmpty()
            return host.ifBlank { kind.name }
        }
    }
}
