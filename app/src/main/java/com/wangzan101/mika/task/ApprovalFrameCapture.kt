package com.wangzan101.mika.task

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.wangzan101.mika.core.safety.gate.PendingAction
import com.wangzan101.mika.core.safety.gate.SensitiveActionRules
import com.wangzan101.mika.core.safety.gate.SensitiveFrameRedaction
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import com.wangzan101.mika.core.supervise.RemoteControlApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/** Captures the current task window via the guarded screen port, never a root or cached-frame fallback. */
internal class ApprovalFrameCapture(private val screen: ScreenPort) {
    suspend fun capture(action: PendingAction, stillWaiting: () -> Boolean): ByteArray? {
        val signature = action.beforeSig ?: return null
        if (action.reason.humanOnly || !stillWaiting()) return null
        return try {
            val before = screen.peek()
            if (!SensitiveActionRules.cloudCaptureAllowed(before) ||
                SensitiveActionRules.signature(before) != signature || !stillWaiting()) return null
            val raw = screen.screenshotForExternalModel(before) ?: return null
            val png = try { withContext(Dispatchers.Default) { encodeRedacted(raw, before) } }
            finally { raw.fill(0) }
            val after = screen.peek()
            png?.takeIf { stillWaiting() && SensitiveActionRules.signature(after) == signature &&
                SensitiveActionRules.cloudCaptureAllowed(after) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Do not log image bytes, window labels, or capture errors in the supervision timeline.
            null
        }
    }

    private fun encodeRedacted(bytes: ByteArray, screen: com.wangzan101.mika.core.screen.uistate.ScreenSnapshot): ByteArray? {
        if (bytes.size !in 1..(8 * 1024 * 1024)) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0 || w.toLong() * h > 32_000_000L || screen.width <= 0 || screen.height <= 0) return null
        val ratioError = kotlin.math.abs(w.toDouble() / h - screen.width.toDouble() / screen.height)
        if (ratioError > 0.015) return null // do not apply full-window rectangles to an unexpected crop
        var sample = 1
        while (maxOf(w, h) / sample > 2160) sample *= 2
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 }) ?: return null
        try {
            // Redact before resampling so interpolation cannot preserve an edge outside the mask.
            val width = bitmap.width
            val height = bitmap.height
            val rects = SensitiveFrameRedaction.controlRegions(screen, width, height) ?: return null
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            val protected = try { SensitiveFrameRedaction.redact(screen, width, height, pixels, rects) }
            finally { pixels.fill(0) }
            if (protected == null) return null
            val masked = try { Bitmap.createBitmap(protected, width, height, Bitmap.Config.ARGB_8888) }
            finally { protected.fill(0) }
            try {
                val scale = minOf(1.0, 1080.0 / maxOf(width, height))
                val output = if (scale == 1.0) masked else Bitmap.createScaledBitmap(
                    masked, (width * scale).roundToInt().coerceAtLeast(1), (height * scale).roundToInt().coerceAtLeast(1), true)
                try {
                    val data = ByteArrayOutputStream()
                    if (!output.compress(Bitmap.CompressFormat.PNG, 100, data) || data.size() > RemoteControlApi.MAX_APPROVAL_PNG) return null
                    return data.toByteArray()
                } finally {
                    if (output !== masked) output.recycle()
                }
            } finally {
                masked.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    }
}
