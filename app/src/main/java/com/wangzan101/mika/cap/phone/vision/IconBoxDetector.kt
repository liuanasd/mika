package com.wangzan101.mika.cap.phone.vision

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.util.Log
import com.wangzan101.mika.core.screen.vision.IconBox
import com.wangzan101.mika.core.screen.vision.SomAnnotator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * 端侧轻量“去壳版 OmniParser”图标框检测器（YOLOv8 `icon_detect.onnx`）：
 * - 使用 ONNX Runtime Mobile 在 `Dispatchers.Default` 上按需异步推理；
 * - 支持可选权重路径 `files/models/icon_detect.onnx`（未部署权重时立即平滑降级返回空列表，绝不阻塞启动或崩溃）。
 */
internal class IconBoxDetector(
    private val modelFile: File,
    private val inputSize: Int = DEFAULT_INPUT_SIZE,
    private val confThreshold: Float = DEFAULT_CONF_THRESHOLD,
    private val iouThreshold: Float = DEFAULT_IOU_THRESHOLD,
) {
    constructor(context: Context) : this(File(File(context.filesDir, "models"), MODEL_FILE_NAME))

    @Volatile private var sessionInitialized = false
    @Volatile private var ortEnv: OrtEnvironment? = null
    @Volatile private var ortSession: OrtSession? = null

    fun isModelAvailable(): Boolean = modelFile.isFile && modelFile.length() > 0L

    private fun ensureSession(): Pair<OrtEnvironment, OrtSession>? {
        if (!isModelAvailable()) return null
        ortSession?.let { sess ->
            ortEnv?.let { env -> return env to sess }
        }
        if (sessionInitialized) return null
        synchronized(this) {
            ortSession?.let { sess ->
                ortEnv?.let { env -> return env to sess }
            }
            if (sessionInitialized) return null
            sessionInitialized = true
            return runCatching {
                val env = OrtEnvironment.getEnvironment()
                val opts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(2)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                }
                val sess = env.createSession(modelFile.absolutePath, opts)
                ortEnv = env
                ortSession = sess
                env to sess
            }.onFailure { err ->
                Log.w(TAG, "Failed to initialize ONNX icon_detect session, degrading cleanly", err)
            }.getOrNull()
        }
    }

    suspend fun detect(imageBytes: ByteArray?): List<IconBox> {
        if (imageBytes == null || imageBytes.isEmpty() || !isModelAvailable()) return emptyList()
        return withContext(Dispatchers.Default) {
            val bmp = runCatching { BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size) }.getOrNull()
                ?: return@withContext emptyList()
            try {
                detectBitmap(bmp)
            } finally {
                bmp.recycle()
            }
        }
    }

    suspend fun detectBitmap(bitmap: Bitmap): List<IconBox> {
        if (!isModelAvailable()) return emptyList()
        return withContext(Dispatchers.Default) {
            val (env, session) = ensureSession() ?: return@withContext emptyList()
            val srcW = bitmap.width.coerceAtLeast(1)
            val srcH = bitmap.height.coerceAtLeast(1)
            val scale = min(inputSize.toFloat() / srcW, inputSize.toFloat() / srcH)
            val newW = (srcW * scale).toInt().coerceIn(1, inputSize)
            val newH = (srcH * scale).toInt().coerceIn(1, inputSize)
            val padX = (inputSize - newW) / 2f
            val padY = (inputSize - newH) / 2f

            val letterboxed = Bitmap.createBitmap(inputSize, inputSize, Bitmap.Config.ARGB_8888)
            val resized = Bitmap.createScaledBitmap(bitmap, newW, newH, true)
            try {
                Canvas(letterboxed).apply {
                    drawColor(Color.rgb(114, 114, 114))
                    drawBitmap(resized, padX, padY, null)
                }
                val pixels = IntArray(inputSize * inputSize)
                letterboxed.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)
                val hw = inputSize * inputSize
                val chw = FloatBuffer.allocate(3 * hw)
                for (i in 0 until hw) {
                    val p = pixels[i]
                    chw.put(i, ((p shr 16) and 0xFF) / 255f)
                    chw.put(hw + i, ((p shr 8) and 0xFF) / 255f)
                    chw.put(2 * hw + i, (p and 0xFF) / 255f)
                }
                chw.rewind()
                val inputName = session.inputNames.firstOrNull() ?: return@withContext emptyList()
                val shape = longArrayOf(1L, 3L, inputSize.toLong(), inputSize.toLong())
                OnnxTensor.createTensor(env, chw, shape).use { tensor ->
                    session.run(mapOf(inputName to tensor)).use { outputs ->
                        val rawOut = outputs.firstOrNull()?.value ?: return@withContext emptyList()
                        decodeOnnxOutput(rawOut, srcW, srcH, scale, padX, padY, confThreshold, iouThreshold)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "ONNX icon detection failed, degrading cleanly", t)
                emptyList()
            } finally {
                resized.recycle()
                letterboxed.recycle()
            }
        }
    }

    fun close() {
        runCatching { ortSession?.close() }
        ortSession = null
    }

    companion object {
        private const val TAG = "IconBoxDetector"
        const val MODEL_FILE_NAME = "icon_detect.onnx"
        const val DEFAULT_INPUT_SIZE = 640
        const val DEFAULT_CONF_THRESHOLD = 0.25f
        const val DEFAULT_IOU_THRESHOLD = 0.45f

        internal fun decodeOnnxOutput(
            raw: Any,
            srcW: Int,
            srcH: Int,
            scale: Float,
            padX: Float,
            padY: Float,
            confThreshold: Float = DEFAULT_CONF_THRESHOLD,
            iouThreshold: Float = DEFAULT_IOU_THRESHOLD,
        ): List<IconBox> {
            @Suppress("UNCHECKED_CAST")
            val batch = (raw as? Array<*>)?.firstOrNull() as? Array<FloatArray> ?: return emptyList()
            if (batch.isEmpty()) return emptyList()
            return decodeYoloMatrix(batch, srcW, srcH, scale, padX, padY, confThreshold, iouThreshold)
        }

        /** 解析 YOLOv8 导出张量（支持 `[channels, anchors]` 与 `[anchors, channels]` 两种常见布局）。 */
        internal fun decodeYoloMatrix(
            matrix: Array<FloatArray>,
            srcW: Int,
            srcH: Int,
            scale: Float,
            padX: Float,
            padY: Float,
            confThreshold: Float = DEFAULT_CONF_THRESHOLD,
            iouThreshold: Float = DEFAULT_IOU_THRESHOLD,
        ): List<IconBox> {
            val rows = matrix.size
            val cols = matrix.firstOrNull()?.size ?: 0
            if (rows == 0 || cols == 0) return emptyList()
            val candidates = mutableListOf<IconBox>()
            // [channels, numBoxes] (e.g. 5 x 8400) vs [numBoxes, channels] (e.g. 8400 x 5 / 300 x 6)
            val channelsFirst = when {
                cols < 5 && rows >= 5 -> true
                rows < 5 -> false
                else -> rows in 5..12 && cols > rows
            }
            val count = if (channelsFirst) cols else rows
            val channels = if (channelsFirst) rows else cols
            if (channels < 5) return emptyList()
            for (i in 0 until count) {
                val cx = if (channelsFirst) matrix[0][i] else matrix[i][0]
                val cy = if (channelsFirst) matrix[1][i] else matrix[i][1]
                val w = if (channelsFirst) matrix[2][i] else matrix[i][2]
                val h = if (channelsFirst) matrix[3][i] else matrix[i][3]
                var bestConf = 0f
                for (c in 4 until channels) {
                    val v = if (channelsFirst) matrix[c][i] else matrix[i][c]
                    if (v > bestConf) bestConf = v
                }
                if (bestConf < confThreshold) continue
                val x1Px = ((cx - w / 2f) - padX) / scale
                val y1Px = ((cy - h / 2f) - padY) / scale
                val x2Px = ((cx + w / 2f) - padX) / scale
                val y2Px = ((cy + h / 2f) - padY) / scale
                val l = ((x1Px / srcW) * 999f).toInt().coerceIn(0, 999)
                val t = ((y1Px / srcH) * 999f).toInt().coerceIn(0, 999)
                val r = ((x2Px / srcW) * 999f).toInt().coerceIn(0, 999)
                val b = ((y2Px / srcH) * 999f).toInt().coerceIn(0, 999)
                if (r - l >= 8 && b - t >= 8) {
                    candidates += IconBox(listOf(l, t, r, b), bestConf)
                }
            }
            return nms(candidates, iouThreshold)
        }

        internal fun nms(boxes: List<IconBox>, iouThreshold: Float): List<IconBox> {
            val sorted = boxes.sortedByDescending { it.confidence }
            val kept = mutableListOf<IconBox>()
            for (box in sorted) {
                if (kept.none { SomAnnotator.iou(it.bounds, box.bounds) >= iouThreshold }) {
                    kept += box
                }
            }
            return kept
        }
    }
}
