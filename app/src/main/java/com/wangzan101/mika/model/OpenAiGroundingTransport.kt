package com.wangzan101.mika.model

import android.util.Base64
import com.wangzan101.mika.core.agent.VisualGroundingClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.net.HttpURLConnection
import java.net.URL

/**
 * 独立视觉定位链路 OpenAI 兼容传输层（支持 UI-TARS / Qwen2.5-VL / 豆包视觉定位 / 私有部署服务）。
 * 任何网络异常或超时均安全返回 null，交由上层无感降级至主规划模型。
 */
object OpenAiGroundingTransport {

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun locate(
        config: VisualGroundingClient.GroundingConfig,
        targetDescription: String,
        screenshotJpeg: ByteArray,
        displayWidth: Int,
        displayHeight: Int,
    ): VisualGroundingClient.GroundedPoint? {
        if (!config.isConfigured) return null
        return VisualGroundingClient.locate(
            targetDescription = targetDescription,
            screenshotJpeg = screenshotJpeg,
            displayWidth = displayWidth,
            displayHeight = displayHeight,
            timeoutMs = config.timeoutMs,
            preferThousandGrid = config.preferThousandGrid,
        ) { prompt, jpeg ->
            postVision(config, prompt, jpeg)
        }
    }

    private suspend fun postVision(
        config: VisualGroundingClient.GroundingConfig,
        prompt: String,
        jpeg: ByteArray,
    ): String? = withContext(Dispatchers.IO) {
        val base = config.baseUrl.trimEnd('/')
        val endpoint = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
        val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        val payload = buildJsonObject {
            put("model", config.model)
            put("temperature", 0.0)
            put("max_tokens", 96)
            put(
                "messages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put(
                                "content",
                                buildJsonArray {
                                    add(buildJsonObject { put("type", "text"); put("text", prompt) })
                                    add(
                                        buildJsonObject {
                                            put("type", "image_url")
                                            put(
                                                "image_url",
                                                buildJsonObject { put("url", "data:image/jpeg;base64,$b64") },
                                            )
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            )
        }.toString()

        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = config.timeoutMs.toInt().coerceIn(1000, 15000)
            readTimeout = config.timeoutMs.toInt().coerceIn(1000, 15000)
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            if (config.apiKey.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer ${config.apiKey.trim()}")
            }
        }
        try {
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) return@withContext null
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val root = json.parseToJsonElement(body) as? JsonObject ?: return@withContext null
            val choices = root["choices"] as? JsonArray ?: return@withContext null
            val first = choices.firstOrNull() as? JsonObject ?: return@withContext null
            val message = first["message"] as? JsonObject ?: return@withContext null
            (message["content"] as? JsonPrimitive)?.contentOrNull
        } catch (_: Throwable) {
            null
        } finally {
            conn.disconnect()
        }
    }
}
