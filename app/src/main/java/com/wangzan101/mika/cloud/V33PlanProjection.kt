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
) : Closeable {
    val hasImage: Boolean get() = capture?.image?.size?.let { it in 1..(120 * 1024) } == true
    fun current(service: com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility,
                leaseValid: () -> Boolean): Boolean =
        capture?.let { V33Visual.current(service, it, leaseValid) } ?: false
    fun jpeg(): String? = capture?.image?.takeIf { hasImage }?.let { Base64.encodeToString(it, Base64.NO_WRAP) }

    override fun close() {
        capture?.close()
        capture = null
    }
}

internal object V33PlanProjection {
    // Encode the image crop, not the entire display, even when an island or a
    // system bar shifted the origin. Rounding must never create another target.
    private fun normalized(box: Rect, crop: Rect): List<Int>? {
        if (box.width() < 4 || box.height() < 4 || !crop.contains(box)) return null
        fun scale(p: Int, origin: Int, size: Int) = (((p - origin) * 1000L + size / 2) / size).toInt()
        val out = listOf(scale(box.left, crop.left, crop.width()), scale(box.top, crop.top, crop.height()),
            scale(box.right, crop.left, crop.width()), scale(box.bottom, crop.top, crop.height()))
        return out.takeIf { it[0] < it[2] && it[1] < it[3] }
    }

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
        if (result.lines.isEmpty()) {
            // Pure-graphics game / Canvas screen with zero OCR text: still ship the sanitized JPEG
            // with a valid central VisualRegion anchor so the VLM can issue [0,1000] gestures.
            val img = result.image
            if (img == null || img.isEmpty()) return null
            val canvasAnchor = PlanControl(
                ref = "e1", resource = "", text = "", role = V36Glyphs.ROLE,
                clickable = true, editable = false, scrollable = true,
                hint = "", checked = null, search = false, path = "",
                protectedParent = false, actionLabel = "",
                bounds1000 = listOf(250, 250, 750, 750),
            )
            return PlanFrame(native.pkg, native.version, native.stamp, native.window, native.generation,
                listOf(canvasAnchor), newPlanId(), native.foreground, native.nodeCount, native.visualGate, Rect(crop), native)
        }
        val controls = mutableListOf<PlanControl>()
        val proof = mutableListOf<UiElement>()
        var bytes = 0
        for (line in result.lines) {
            val text = line.text.trim()
            val glyph = line.glyph
            if (text.isEmpty() != (glyph != null)) continue
            // Do not silently drop sensitive rows and then upload their pixels unless owner enabled override.
            if (!allowAllSensitive) {
                planRequire(!PlanPrivacy.protected(text), "STOP_PRIVATE_SURFACE", "页面涉及隐私，请亲自处理。")
            }
            if (!PlanPrivacy.safeLabel(text, 160)) continue
            val box = line.bounds
            val normalized = normalized(box, crop) ?: continue
            val ref = "e" + (controls.size + 1)
            val role = if (glyph == null) "OcrText" else V36Glyphs.ROLE
            val item = PlanControl(ref, "", text, role, true, false, true, "", null,
                false, "", false, glyph?.shape?.actionLabel.orEmpty(), bounds1000 = normalized, glyph = glyph)
            proof += UiElement(ref, item.role, text, box.centerX(), box.centerY(),
                listOf(box.left, box.top, box.right, box.bottom), null, true, false, true)
            val size = item.projected().toString().toByteArray().size + 1
            if (controls.size >= 80 || bytes + size > 33_000) break
            bytes += size
            controls += item
        }
        if (controls.isEmpty()) return null
        if (!allowAllSensitive) {
            planRequire(SensitiveActionRules.cloudCaptureAllowed(
                ScreenSnapshot("visual", native.pkg, proof, crop.right, crop.bottom)),
                "STOP_PRIVATE_SURFACE", "当前页面无法安全识别，请亲自处理。")
        }
        return PlanFrame(native.pkg, native.version, native.stamp, native.window, native.generation,
            controls, newPlanId(), native.foreground, native.nodeCount, native.visualGate, Rect(crop), native)
    }
}
