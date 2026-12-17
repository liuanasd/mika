package com.wangzan101.mika.cloud

import android.graphics.Rect
import android.util.Base64
import com.wangzan101.mika.core.safety.gate.SensitiveActionRules
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement
import java.io.Closeable

/**
 * A JPEG, when present, belongs only to this planning exchange. A PlanFrame
 * contains neither pixels nor detachable coordinates from a model.
 */
internal class V33Observation(
    val frame: PlanFrame,
    private var capture: V33Visual.Result? = null,
    private var rawJpeg: ByteArray? = null,
) : Closeable {
    val hasImage: Boolean get() = (rawJpeg ?: capture?.image)?.size?.let { it in 1..(120 * 1024) } == true
    fun current(service: com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility,
                leaseValid: () -> Boolean): Boolean =
        if (rawJpeg != null) leaseValid()
        else capture?.let { V33Visual.current(service, it, leaseValid) } ?: false
    fun jpeg(): String? = (rawJpeg ?: capture?.image)?.takeIf { hasImage }?.let { Base64.encodeToString(it, Base64.NO_WRAP) }

    override fun close() {
        capture?.close()
        capture = null
        rawJpeg = null
    }
}

internal object V33PlanProjection {
    // Encode the image crop, not the entire display, even when an island or a
    // system bar shifted the origin. Rounding must never create another target.
    internal fun normalizedInCrop(boxLeft: Int, boxTop: Int, boxRight: Int, boxBottom: Int, cropLeft: Int, cropTop: Int, cropRight: Int, cropBottom: Int): List<Int>? {
        val cw = cropRight - cropLeft
        val ch = cropBottom - cropTop
        if (cw <= 0 || ch <= 0) return null
        val cl = boxLeft.coerceIn(cropLeft, cropRight)
        val ct = boxTop.coerceIn(cropTop, cropBottom)
        val cr = boxRight.coerceIn(cropLeft, cropRight)
        val cb = boxBottom.coerceIn(cropTop, cropBottom)
        if (cr - cl < 4 || cb - ct < 4) return null
        fun scale(p: Int, origin: Int, size: Int) = (((p - origin) * 1000L + size / 2) / size).toInt().coerceIn(0, 1000)
        val l = scale(cl, cropLeft, cw)
        val t = scale(ct, cropTop, ch)
        val r = scale(cr, cropLeft, cw).coerceIn((l + 1).coerceAtMost(1000), 1000)
        val b = scale(cb, cropTop, ch).coerceIn((t + 1).coerceAtMost(1000), 1000)
        return listOf(l, t, r, b).takeIf { it[0] < it[2] && it[1] < it[3] }
    }

    private fun normalized(box: Rect, crop: Rect): List<Int>? =
        normalizedInCrop(box.left, box.top, box.right, box.bottom, crop.left, crop.top, crop.right, crop.bottom)

    /** A text-only retry may reference the same OCR prefix, never the unknown icons.
     * Keep the frame id/receipt identical; do not re-number any target. */
    fun textOnly(frame: PlanFrame): PlanFrame {
        if (frame.items.none { it.glyph != null }) return frame
        val retained = frame.items.takeWhile { it.glyph == null }
        if (frame.region == null || retained.isEmpty() ||
            retained.any { it.role != "OcrText" || it.text.isBlank() } ||
            frame.items.drop(retained.size).any { it.role != V36Glyphs.ROLE || it.glyph == null })
            throw PlanHalt("NO_SAFE_SURFACE", "当前图片通道不可用，屏幕上没有可复核的文字目标。", "HELD")
        return PlanFrame(frame.pkg, frame.version, frame.stamp, frame.window, frame.generation,
            retained, frame.id, frame.foreground, frame.nodeCount, frame.visualGate, frame.region,
            frame.nativeSource, frame.localTitleDigest)
    }

    fun project(native: PlanFrame, result: V33Visual.Result): PlanFrame? {
        val crop = result.region?.takeUnless { it.isEmpty } ?: return null
        if (!native.visualEligible || native.obscured || native.region != null ||
            result.status != "OK") return null
        val allowAllSensitive = com.wangzan101.mika.settings.SafetyPreferences.current().allowAllSensitive
        // Hybrid L2 frame: retain native accessibility controls re-normalized strictly into `crop`
        // (never mixing full-screen bounds_1000 with cropped screenshot coordinates!) AND supplement
        // with any non-duplicate OCR text boxes. For pure-graphics/Canvas/game screens with zero
        // controls, keep controls empty so Relay hashes real JPEG pixels without a fake placeholder box!
        val controls = mutableListOf<PlanControl>()
        var bytes = 0
        for (item in native.items) {
            if (controls.size >= 80) break
            val renormalized = when {
                item.screenBounds != null -> normalized(item.screenBounds, crop) ?: continue
                native.geometry != null && item.bounds1000.size == 4 ->
                    native.geometry.copy(
                        cropLeft = crop.left, cropTop = crop.top,
                        cropRight = crop.right, cropBottom = crop.bottom,
                    ).fullScreenNormToCropNorm(item.bounds1000) ?: continue
                else -> item.bounds1000
            }
            val projectedItem = item.copy(bounds1000 = renormalized)
            val size = projectedItem.projected().toString().toByteArray().size + 1
            if (bytes + size > 33_000) break
            bytes += size
            controls += projectedItem
        }
        val existingTexts = controls.mapTo(HashSet()) { V33VisualPolicy.folded(it.text) }
        var nextIdx = controls.size
        for (line in result.lines) {
            if (controls.size >= 80) break
            val text = line.text.trim()
            val glyph = line.glyph
            if (text.isEmpty() != (glyph != null)) continue
            if (!allowAllSensitive) {
                planRequire(!PlanPrivacy.protected(text), "STOP_PRIVATE_SURFACE", "页面涉及隐私，请亲自处理。")
            }
            if (text.isNotEmpty() && V33VisualPolicy.folded(text) in existingTexts) continue
            val box = line.bounds
            val normalized = normalized(box, crop) ?: continue
            nextIdx++
            val ref = "e$nextIdx"
            val role = if (glyph == null) "OcrText" else V36Glyphs.ROLE
            val item = PlanControl(ref, "", text.take(160), role, true, false, true, "", null,
                false, "", false, glyph?.shape?.actionLabel.orEmpty(), bounds1000 = normalized, glyph = glyph)
            val size = item.projected().toString().toByteArray().size + 1
            if (bytes + size > 33_000) break
            bytes += size
            controls += item
            if (text.isNotEmpty()) existingTexts += V33VisualPolicy.folded(text)
        }
        if (controls.isEmpty()) {
            val img = result.image
            if (img == null || img.isEmpty()) return null
        }
        val geo = FrameGeometry(
            displayId = native.boundDisplay,
            windowId = native.window,
            displayWidth = native.geometry?.displayWidth ?: crop.right.coerceAtLeast(crop.width()),
            displayHeight = native.geometry?.displayHeight ?: crop.bottom.coerceAtLeast(crop.height()),
            captureWidth = crop.width(),
            captureHeight = crop.height(),
            cropLeft = crop.left,
            cropTop = crop.top,
            cropRight = crop.right,
            cropBottom = crop.bottom,
        )
        return PlanFrame(native.pkg, native.version, native.stamp, native.window, native.generation,
            controls, newPlanId(), native.foreground, native.nodeCount, native.visualGate, Rect(crop), native,
            localTitleDigest = native.localTitleDigest, boundDisplay = native.boundDisplay,
            geometry = geo, supportsMultiTouch = native.supportsMultiTouch)
    }
}
