package com.wangzan101.mika.cap.phone.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import com.wangzan101.mika.core.screen.vision.SomBox
import com.wangzan101.mika.core.screen.vision.SomSource
import java.io.ByteArrayOutputStream
import kotlin.math.max

/**
 * 本地 Set-of-Mark（SoM）数字标注绘制器：
 * 在发往多模态模型的截屏上叠加清晰的高对比框与 `[1]`、`[2]` 编号标签，为零成本端侧视觉识屏提供精确落点参照。
 */
internal object SomBitmapRenderer {
    fun annotateBytes(imageBytes: ByteArray, boxes: List<SomBox>): ByteArray {
        if (boxes.isEmpty() || imageBytes.isEmpty()) return imageBytes
        val decoded = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size) ?: return imageBytes
        val mutable = decoded.copy(Bitmap.Config.ARGB_8888, true)
        decoded.recycle()
        if (mutable == null) return imageBytes
        return try {
            drawBoxes(mutable, boxes)
            ByteArrayOutputStream().also { out ->
                mutable.compress(Bitmap.CompressFormat.JPEG, 78, out)
            }.toByteArray()
        } finally {
            mutable.recycle()
        }
    }

    fun drawBoxes(bitmap: Bitmap, boxes: List<SomBox>) {
        if (boxes.isEmpty()) return
        val canvas = Canvas(bitmap)
        val w = bitmap.width.toFloat().coerceAtLeast(1f)
        val h = bitmap.height.toFloat().coerceAtLeast(1f)
        val strokePx = max(2f, minOf(w, h) * 0.003f)
        val textPx = max(16f, minOf(w, h) * 0.024f)

        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokePx
        }
        val tagBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = textPx
            isFakeBoldText = true
        }
        val pad = textPx * 0.25f

        for (box in boxes) {
            if (box.bounds.size != 4) continue
            val color = when (box.source) {
                SomSource.TREE -> Color.rgb(37, 99, 235)   // Blue
                SomSource.OCR -> Color.rgb(16, 185, 129)   // Emerald
                SomSource.ICON -> Color.rgb(245, 158, 11)  // Amber
            }
            strokePaint.color = color
            tagBgPaint.color = color

            val left = (box.bounds[0].coerceIn(0, 999) / 999f) * w
            val top = (box.bounds[1].coerceIn(0, 999) / 999f) * h
            val right = (box.bounds[2].coerceIn(0, 999) / 999f) * w
            val bottom = (box.bounds[3].coerceIn(0, 999) / 999f) * h
            if (right <= left || bottom <= top) continue

            canvas.drawRect(left, top, right, bottom, strokePaint)

            val tag = "[${box.id}]"
            val tagW = textPaint.measureText(tag) + pad * 2f
            val fm = textPaint.fontMetrics
            val tagH = (fm.descent - fm.ascent) + pad * 1.4f
            val bgLeft = left.coerceIn(0f, (w - tagW).coerceAtLeast(0f))
            val bgTop = if (top >= tagH) top - tagH else top
            val bgRect = RectF(bgLeft, bgTop, bgLeft + tagW, bgTop + tagH)
            canvas.drawRoundRect(bgRect, 4f, 4f, tagBgPaint)
            canvas.drawText(tag, bgLeft + pad, bgTop + pad * 0.7f - fm.ascent, textPaint)
        }
    }
}
