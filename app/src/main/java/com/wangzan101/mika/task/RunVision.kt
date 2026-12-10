package com.wangzan101.mika.task

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import com.wangzan101.mika.cap.phone.vision.SomBitmapRenderer
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.run.record.RunSink
import com.wangzan101.mika.core.screen.vision.ConfiguredVisionProvider
import com.wangzan101.mika.core.screen.vision.OkHttpVisionTransport
import com.wangzan101.mika.core.screen.vision.OnDemandVisionRuntime
import com.wangzan101.mika.core.screen.vision.VisionImage
import com.wangzan101.mika.core.screen.vision.VisionImagePort
import com.wangzan101.mika.core.screen.vision.VisionMetrics
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val visionTransport by lazy { OkHttpVisionTransport() }

internal fun TaskRun.runtimeOnDemandVision(sink: RunSink): OnDemandVisionRuntime? {
    val cfg = modelSnapshot?.onDemandVisionConfig ?: return null
    return OnDemandVisionRuntime(
        ConfiguredVisionProvider(cfg, visionTransport),
        AndroidSomImagePort,
        VisionMetrics { capture, somDraw, api ->
            sink.event(RunEvent.State(System.currentTimeMillis(), "vision_span",
                "capture_ms=$capture som_draw_ms=$somDraw vlm_api_ms=$api"))
        },
    )
}

// The task-loop sends bound frames through its closed vision role.
internal fun cloudOnDemandVision(): OnDemandVisionRuntime = OnDemandVisionRuntime(
    com.wangzan101.mika.core.screen.vision.VisionProvider { _, _ -> null }, AndroidSomImagePort,
)

private object AndroidSomImagePort : VisionImagePort {
    override suspend fun annotate(png: ByteArray, boxes: List<com.wangzan101.mika.core.screen.vision.SomBox>, maxLongEdge: Int): VisionImage? =
        withContext(Dispatchers.Default) {
            if (maxLongEdge !in 1..1080 || png.isEmpty()) return@withContext null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(png, 0, png.size, bounds)
            val longEdge = maxOf(bounds.outWidth, bounds.outHeight)
            if (longEdge <= 0) return@withContext null
            var sample = 1
            while (longEdge / (sample * 2) >= maxLongEdge) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = BitmapFactory.decodeByteArray(png, 0, png.size, options) ?: return@withContext null
            try {
                val scale = (maxLongEdge.toDouble() / maxOf(decoded.width, decoded.height)).coerceAtMost(1.0)
                val w = (decoded.width * scale).roundToInt().coerceAtLeast(1)
                val h = (decoded.height * scale).roundToInt().coerceAtLeast(1)
                val annotated = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                try {
                    Canvas(annotated).drawBitmap(decoded, null, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
                    SomBitmapRenderer.drawBoxes(annotated, boxes)
                    ByteArrayOutputStream().use { out ->
                        if (!annotated.compress(Bitmap.CompressFormat.JPEG, 80, out)) null
                        else VisionImage("image/jpeg", out.toByteArray(), w, h)
                    }
                } finally { annotated.recycle() }
            } finally { decoded.recycle() }
        }
}
