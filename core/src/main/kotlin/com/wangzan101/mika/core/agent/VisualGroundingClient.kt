package com.wangzan101.mika.core.agent

import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

/**
 * 快慢双栈视觉定位客户端（Visual Grounding Client）：
 * 将「任务规划（慢思考主模型）」与「UI 坐标视觉定位（快视觉定位模型，如 UI-TARS / Qwen2.5-VL / 豆包视觉定位）」解耦为两条独立链路。
 *
 * 能力边界：
 * 1. 兼容主流开源与商用定位输出格式：
 *    - 边界框中心：`<|box_start|>(x1,y1),(x2,y2)<|box_end|>`、`box_2d: [y1, x1, y2, x2]`、`[x1, y1, x2, y2]`
 *    - 单点坐标：`{"x": 420, "y": 815}`、`click(x=420, y=815)`、`point=[0.42, 0.81]`、`(420, 815)`
 * 2. 自动判别坐标空间（0..1 归一化 / 0..1000 网格 / 物理像素）并精准换算为虚拟屏逻辑像素坐标；
 * 3. 超时、网络异常或输出无法解析时返回 null，调用方零感知降级回主规划模型。
 */
object VisualGroundingClient {

    const val DEFAULT_TIMEOUT_MS = 6_000L

    data class GroundingConfig(
        val baseUrl: String,
        val apiKey: String,
        val model: String,
        val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        /** 是否默认按 0..1000 归一化坐标解析整数点（UI-TARS / Qwen2.5-VL / 豆包均默认 0..1000）。 */
        val preferThousandGrid: Boolean = true,
    ) {
        val isConfigured: Boolean
            get() = baseUrl.isNotBlank() && model.isNotBlank()
    }

    data class GroundedPoint(
        val x: Int,
        val y: Int,
        val normalizedX: Double,
        val normalizedY: Double,
        val latencyMs: Long = 0L,
        val rawResponse: String = "",
    )

    fun buildPrompt(targetDescription: String): String =
        "Locate the UI element described as: \"$targetDescription\". " +
            "Return ONLY the target center coordinates in 0-1000 normalized grid as JSON: {\"x\": <0-1000>, \"y\": <0-1000>}."

    /**
     * 异步调用独立视觉定位链路；超时或失败自动返回 null（由上层优雅降级回主模型）。
     */
    suspend fun locate(
        targetDescription: String,
        screenshotJpeg: ByteArray,
        displayWidth: Int,
        displayHeight: Int,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        preferThousandGrid: Boolean = true,
        now: () -> Long = System::currentTimeMillis,
        transport: suspend (prompt: String, imageJpeg: ByteArray) -> String?,
    ): GroundedPoint? {
        if (targetDescription.isBlank() || screenshotJpeg.isEmpty() || displayWidth <= 0 || displayHeight <= 0) return null
        val t0 = now()
        val raw = runCatching {
            withTimeoutOrNull(timeoutMs.coerceAtLeast(500L)) {
                transport(buildPrompt(targetDescription), screenshotJpeg)
            }
        }.getOrNull() ?: return null
        val elapsed = (now() - t0).coerceAtLeast(0L)
        return parseCoordinates(raw, displayWidth, displayHeight, preferThousandGrid)?.copy(
            latencyMs = elapsed,
            rawResponse = raw.take(160),
        )
    }

    private val JSON_XY_REGEX = Regex(""""x"\s*:\s*(-?\d+(?:\.\d+)?)\s*,\s*"y"\s*:\s*(-?\d+(?:\.\d+)?)""")
    private val NAMED_XY_REGEX = Regex("""\bx\s*=\s*(-?\d+(?:\.\d+)?)\s*,\s*y\s*=\s*(-?\d+(?:\.\d+)?)""")
    private val BOX_2D_REGEX = Regex("""box_2d\s*["']?\s*[:=]\s*\[\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*]""")
    private val TWO_PAIRS_REGEX = Regex("""\(\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*\)\s*,?\s*\(\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*\)""")
    private val QUAD_ARRAY_REGEX = Regex("""\[\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*]""")
    private val PAIR_REGEX = Regex("""[\[(]\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*[\])]""")

    fun parseCoordinates(
        rawText: String,
        displayWidth: Int,
        displayHeight: Int,
        preferThousandGrid: Boolean = true,
    ): GroundedPoint? {
        if (displayWidth <= 0 || displayHeight <= 0 || rawText.isBlank()) return null

        // 1. Explicit {"x": ..., "y": ...} or click(x=..., y=...)
        JSON_XY_REGEX.find(rawText)?.let { m ->
            return toPoint(m.groupValues[1].toDouble(), m.groupValues[2].toDouble(), displayWidth, displayHeight, preferThousandGrid, rawText)
        }
        NAMED_XY_REGEX.find(rawText)?.let { m ->
            return toPoint(m.groupValues[1].toDouble(), m.groupValues[2].toDouble(), displayWidth, displayHeight, preferThousandGrid, rawText)
        }
        // 2. Gemini / Qwen box_2d: [ymin, xmin, ymax, xmax] -> center = ((xmin+xmax)/2, (ymin+ymax)/2)
        BOX_2D_REGEX.find(rawText)?.let { m ->
            val y1 = m.groupValues[1].toDouble()
            val x1 = m.groupValues[2].toDouble()
            val y2 = m.groupValues[3].toDouble()
            val x2 = m.groupValues[4].toDouble()
            return toPoint((x1 + x2) / 2.0, (y1 + y2) / 2.0, displayWidth, displayHeight, preferThousandGrid = true, rawText = rawText)
        }
        // 3. Two corner points: (x1,y1),(x2,y2)
        TWO_PAIRS_REGEX.find(rawText)?.let { m ->
            val x1 = m.groupValues[1].toDouble()
            val y1 = m.groupValues[2].toDouble()
            val x2 = m.groupValues[3].toDouble()
            val y2 = m.groupValues[4].toDouble()
            return toPoint((x1 + x2) / 2.0, (y1 + y2) / 2.0, displayWidth, displayHeight, preferThousandGrid, rawText)
        }
        // 4. [x1, y1, x2, y2] bounding box
        QUAD_ARRAY_REGEX.find(rawText)?.let { m ->
            val x1 = m.groupValues[1].toDouble()
            val y1 = m.groupValues[2].toDouble()
            val x2 = m.groupValues[3].toDouble()
            val y2 = m.groupValues[4].toDouble()
            return toPoint((x1 + x2) / 2.0, (y1 + y2) / 2.0, displayWidth, displayHeight, preferThousandGrid, rawText)
        }
        // 5. Simple pair [x, y] or (x, y)
        PAIR_REGEX.find(rawText)?.let { m ->
            return toPoint(m.groupValues[1].toDouble(), m.groupValues[2].toDouble(), displayWidth, displayHeight, preferThousandGrid, rawText)
        }
        return null
    }

    private fun toPoint(
        rawX: Double,
        rawY: Double,
        width: Int,
        height: Int,
        preferThousandGrid: Boolean,
        rawText: String,
    ): GroundedPoint? {
        if (rawX.isNaN() || rawY.isNaN() || rawX < 0.0 || rawY < 0.0) return null
        val (nx, ny) = when {
            // 0.0..1.0 normalized ratio
            rawX <= 1.0 && rawY <= 1.0 -> rawX to rawY
            // 0..1000 normalized grid (UI-TARS / Qwen2.5-VL / Doubao)
            preferThousandGrid && rawX <= 1000.0 && rawY <= 1000.0 -> (rawX / 1000.0) to (rawY / 1000.0)
            // Direct pixel coordinates within virtual display bounds
            rawX <= width.toDouble() && rawY <= height.toDouble() -> (rawX / width.toDouble()) to (rawY / height.toDouble())
            else -> return null
        }
        val px = (nx * width).roundToInt().coerceIn(1, (width - 1).coerceAtLeast(1))
        val py = (ny * height).roundToInt().coerceIn(1, (height - 1).coerceAtLeast(1))
        return GroundedPoint(
            x = px,
            y = py,
            normalizedX = kotlin.math.round(nx * 10000.0) / 10000.0,
            normalizedY = kotlin.math.round(ny * 10000.0) / 10000.0,
            rawResponse = rawText.take(160),
        )
    }
}
