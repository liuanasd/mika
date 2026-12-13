package com.wangzan101.mika.cap.phone.a11y

import android.graphics.Bitmap
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.wangzan101.mika.core.screen.uistate.VisibleTextLine
import com.wangzan101.mika.core.screen.uistate.normalize
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 两套内置模型均在本机运行；同一帧并行识别，完成后才释放位图。两套都出错时抛异常(不当成没字)。 */
internal object PhoneOcr {
    private const val TAG = "PhoneOcr"

    private val chinese: TextRecognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }
    private val latin: TextRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    /** Takes ownership of the bitmap until both native recognizers have finished. */
    suspend fun read(bitmap: Bitmap, rotationDegrees: Int = 0, onReleased: () -> Unit = {}): List<VisibleTextLine> {
        val released=AtomicBoolean()
        fun release() {
            if(released.compareAndSet(false,true)) try { bitmap.recycle() } finally { onReleased() }
        }
        val recognizers = try { listOf(chinese, latin) } catch (e: Exception) {
            release()
            throw e
        }
        val safeDeg = when (rotationDegrees) {
            90, 180, 270 -> rotationDegrees
            else -> 0
        }
        val (logicalW, logicalH) = DisplayRotationMath.logicalSizeForRotation(bitmap.width, bitmap.height, safeDeg)
        val image = try { InputImage.fromBitmap(bitmap, safeDeg) } catch (e: Exception) {
            release()
            throw e
        }
        return suspendCancellableCoroutine { continuation ->
            if (!continuation.isActive) {
                release()
                return@suspendCancellableCoroutine
            }
            val remaining = AtomicInteger(recognizers.size)
            val succeeded = AtomicInteger(0)
            val lines = Collections.synchronizedList(mutableListOf<VisibleTextLine>())

            fun finish(result: Text?) {
                if (result != null) succeeded.incrementAndGet()
                result?.textBlocks?.forEach { block -> block.lines.forEach { line ->
                    val box = line.boundingBox ?: return@forEach
                    val value = line.text.trim()
                    // 有的识别模型不给置信度(为 0),当作没有；按逻辑旋转后的宽高校准坐标（横屏游戏严格对应 width > height）
                    if (value.isNotEmpty()) lines += VisibleTextLine(value, listOf(
                        normalize(box.left, logicalW), normalize(box.top, logicalH),
                        normalize(box.right, logicalW), normalize(box.bottom, logicalH),
                    ), line.confidence.takeIf { it > 0f })
                } }
                if (remaining.decrementAndGet() == 0) {
                    val complete = lines.toList()
                    Log.i(TAG, "OCR ${bitmap.width}x${bitmap.height} (rot=$safeDeg, logical=${logicalW}x${logicalH}) -> ${complete.size} lines")
                    release()
                    // 两套都出错不是「屏上没字」:照实报错,读屏结果才写得出 ocr: failed
                    if (continuation.isActive) {
                        if (succeeded.get() == 0) continuation.resumeWithException(IllegalStateException("text recognition failed"))
                        else continuation.resume(complete)
                    }
                }
            }

            for (recognizer in recognizers) try {
                val task: Task<Text> = recognizer.process(image)
                task.addOnCompleteListener { done ->
                    if (!done.isSuccessful) Log.w(TAG, "recognizer failed: ${done.exception?.javaClass?.simpleName ?: "Unknown"}")
                    finish(if (done.isSuccessful) done.result else null)
                }
            } catch (e: Exception) {
                Log.w(TAG, "recognizer failed: ${e.javaClass.simpleName}")
                finish(null)
            }
        }
    }
}
