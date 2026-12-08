package com.wangzan101.mika.core.learn.memory

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

enum class MemoryProviderKind(val wire: String, val displayName: String) {
    Local("local", "本地加密肖像引擎"),
    Mem0Rest("mem0_rest", "Mem0 REST API（开源兼容）");

    companion object {
        fun fromWire(raw: String?): MemoryProviderKind =
            entries.firstOrNull { it.wire == raw?.trim()?.lowercase() } ?: Local
    }
}

/**
 * 统一记忆供应扩展抽象接口：
 * 默认使用端侧加密 [LocalPortraitMemoryProvider]；
 * 预留开源标准 [Mem0RestMemoryProvider]（对齐 Mem0 `/v1/memories/` REST 协议），支持高阶用户一键切换。
 */
interface MemoryProvider {
    val id: String
    val kind: MemoryProviderKind
    fun activePortraitText(): String
    fun portraitState(): PortraitState
    suspend fun applyOps(ops: List<PortraitOp>): PortraitBatchSummary
    suspend fun addManual(category: PortraitCategory, content: String, pinned: Boolean = true): PortraitMutationResult
    suspend fun editManual(id: String, category: PortraitCategory, content: String, pinned: Boolean? = null): PortraitMutationResult
    suspend fun promoteCandidate(id: String, pinned: Boolean = true): PortraitMutationResult
    suspend fun setPinned(id: String, pinned: Boolean): PortraitMutationResult =
        PortraitMutationResult.Rejected("unsupported", "当前提供方不支持锁定切换")
    suspend fun deleteEntry(id: String): PortraitMutationResult
    suspend fun rollback(): PortraitMutationResult
    suspend fun clearAll()
}

class LocalPortraitMemoryProvider(
    val store: UserPortraitStore,
) : MemoryProvider {
    override val id: String = "local_portrait"
    override val kind: MemoryProviderKind = MemoryProviderKind.Local

    override fun activePortraitText(): String = store.renderCorePortrait()
    override fun portraitState(): PortraitState = store.currentState()
    override suspend fun applyOps(ops: List<PortraitOp>): PortraitBatchSummary = store.applyBackgroundOps(ops)
    override suspend fun addManual(category: PortraitCategory, content: String, pinned: Boolean): PortraitMutationResult = store.addManual(category, content, pinned)
    override suspend fun editManual(id: String, category: PortraitCategory, content: String, pinned: Boolean?): PortraitMutationResult = store.editManual(id, category, content, pinned)
    override suspend fun promoteCandidate(id: String, pinned: Boolean): PortraitMutationResult = store.promoteCandidate(id, pinned)
    override suspend fun setPinned(id: String, pinned: Boolean): PortraitMutationResult = store.setPinned(id, pinned)
    override suspend fun deleteEntry(id: String): PortraitMutationResult = store.deleteEntry(id)
    override suspend fun rollback(): PortraitMutationResult = store.rollback()
    override suspend fun clearAll() = store.clearAll()
}

interface Mem0RestTransport {
    fun request(method: String, url: String, apiKey: String?, bodyJson: String?): Mem0HttpResponse
}

data class Mem0HttpResponse(val code: Int, val body: String) {
    val isSuccessful: Boolean get() = code in 200..299
}

class OkHttpMem0Transport(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build(),
) : Mem0RestTransport {
    override fun request(method: String, url: String, apiKey: String?, bodyJson: String?): Mem0HttpResponse {
        val builder = Request.Builder().url(url).header("Accept", "application/json")
        if (!apiKey.isNullOrBlank()) {
            builder.header("Authorization", "Token $apiKey")
        }
        val media = "application/json; charset=utf-8".toMediaType()
        when (method.uppercase()) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete(bodyJson?.toRequestBody(media))
            "PUT" -> builder.put((bodyJson ?: "{}").toRequestBody(media))
            else -> builder.post((bodyJson ?: "{}").toRequestBody(media))
        }
        return client.newCall(builder.build()).execute().use { resp ->
            Mem0HttpResponse(resp.code, resp.body?.string().orEmpty())
        }
    }
}

/**
 * 预留开源 Mem0 REST API（`https://api.mem0.ai` 或自托管 Mem0 FastAPI）适配层：
 * - 对齐 `/v1/memories/` 增改删查契约；
 * - 本地维持 [localCache] 作为加密缓存与 `pinned` / 500 字上限护栏，远程不可达时静默降级不阻塞主流程。
 */
class Mem0RestMemoryProvider(
    private val endpointUrl: String,
    private val apiKey: () -> String,
    private val userId: () -> String,
    private val localCache: UserPortraitStore,
    private val transport: Mem0RestTransport = OkHttpMem0Transport(),
) : MemoryProvider {
    override val id: String = "mem0_rest"
    override val kind: MemoryProviderKind = MemoryProviderKind.Mem0Rest

    private val baseUrl: String get() = endpointUrl.trim().trimEnd('/')
    private val json = Json { ignoreUnknownKeys = true }

    override fun activePortraitText(): String = localCache.renderCorePortrait()
    override fun portraitState(): PortraitState = localCache.currentState()

    override suspend fun applyOps(ops: List<PortraitOp>): PortraitBatchSummary {
        val summary = localCache.applyBackgroundOps(ops)
        syncOpsToRemote(ops)
        return summary
    }

    override suspend fun addManual(category: PortraitCategory, content: String, pinned: Boolean): PortraitMutationResult {
        val res = localCache.addManual(category, content, pinned = pinned)
        if (res is PortraitMutationResult.Applied && res.entry != null) {
            runCatching { postRemoteMemory(res.entry.category, res.entry.content, pinned = pinned) }
        }
        return res
    }

    override suspend fun editManual(id: String, category: PortraitCategory, content: String, pinned: Boolean?): PortraitMutationResult {
        val res = localCache.editManual(id, category, content, pinned = pinned)
        if (res is PortraitMutationResult.Applied && res.entry != null) {
            runCatching { putRemoteMemory(id, res.entry.category, res.entry.content) }
        }
        return res
    }

    override suspend fun setPinned(id: String, pinned: Boolean): PortraitMutationResult =
        localCache.setPinned(id, pinned)

    override suspend fun promoteCandidate(id: String, pinned: Boolean): PortraitMutationResult {
        val res = localCache.promoteCandidate(id, pinned = pinned)
        if (res is PortraitMutationResult.Applied && res.entry != null) {
            runCatching { postRemoteMemory(res.entry.category, res.entry.content, pinned = pinned) }
        }
        return res
    }

    override suspend fun deleteEntry(id: String): PortraitMutationResult {
        val res = localCache.deleteEntry(id)
        if (res is PortraitMutationResult.Applied) {
            runCatching { deleteRemoteMemory(id) }
        }
        return res
    }

    override suspend fun rollback(): PortraitMutationResult = localCache.rollback()

    override suspend fun clearAll() {
        localCache.clearAll()
        if (baseUrl.isNotEmpty()) {
            runCatching {
                val uid = java.net.URLEncoder.encode(userId(), "UTF-8")
                transport.request("DELETE", "$baseUrl/v1/memories/?user_id=$uid", apiKey(), null)
            }
        }
    }

    suspend fun pullFromRemote(): Int {
        if (baseUrl.isEmpty()) return 0
        return try {
            val uid = java.net.URLEncoder.encode(userId(), "UTF-8")
            val resp = transport.request("GET", "$baseUrl/v1/memories/?user_id=$uid", apiKey(), null)
            if (!resp.isSuccessful || resp.body.isBlank()) return 0
            val el = json.parseToJsonElement(resp.body)
            val arr = (el as? JsonArray) ?: ((el as? JsonObject)?.get("results") as? JsonArray) ?: return 0
            val ops = arr.mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                val text = ((obj["memory"] ?: obj["text"] ?: obj["data"]) as? JsonPrimitive)?.contentOrNull?.trim()
                    ?: return@mapNotNull null
                val catStr = ((obj["metadata"] as? JsonObject)?.get("category") as? JsonPrimitive)?.contentOrNull
                PortraitOp.Add(
                    category = PortraitCategory.fromWireOrNull(catStr) ?: PortraitCategory.BasicPreference,
                    content = text,
                    explicit = true,
                )
            }
            if (ops.isNotEmpty()) localCache.applyBackgroundOps(ops)
            ops.size
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            0
        }
    }

    private fun syncOpsToRemote(ops: List<PortraitOp>) {
        if (baseUrl.isEmpty()) return
        for (op in ops) {
            runCatching {
                when (op) {
                    PortraitOp.Noop -> Unit
                    is PortraitOp.Add -> if (SensitiveFilter.hitPortrait(op.content) == null) {
                        postRemoteMemory(op.category, op.content, pinned = op.explicit)
                    }
                    is PortraitOp.Update -> if (SensitiveFilter.hitPortrait(op.content) == null) {
                        putRemoteMemory(op.targetId, op.category ?: PortraitCategory.BasicPreference, op.content)
                    }
                    is PortraitOp.Delete -> deleteRemoteMemory(op.targetId)
                }
            }
        }
    }

    private fun postRemoteMemory(category: PortraitCategory, content: String, pinned: Boolean) {
        if (baseUrl.isEmpty()) return
        val payload = buildJsonObject {
            put(
                "messages",
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put("role", "user")
                            put("content", content)
                        },
                    ),
                ),
            )
            put("user_id", userId())
            put(
                "metadata",
                buildJsonObject {
                    put("category", category.wire)
                    put("pinned", pinned)
                },
            )
        }.toString()
        transport.request("POST", "$baseUrl/v1/memories/", apiKey(), payload)
    }

    private fun putRemoteMemory(id: String, category: PortraitCategory, content: String) {
        if (baseUrl.isEmpty()) return
        val payload = buildJsonObject {
            put("text", content)
            put("metadata", buildJsonObject { put("category", category.wire) })
        }.toString()
        transport.request("PUT", "$baseUrl/v1/memories/${java.net.URLEncoder.encode(id, "UTF-8")}/", apiKey(), payload)
    }

    private fun deleteRemoteMemory(id: String) {
        if (baseUrl.isEmpty()) return
        transport.request("DELETE", "$baseUrl/v1/memories/${java.net.URLEncoder.encode(id, "UTF-8")}/", apiKey(), null)
    }
}
