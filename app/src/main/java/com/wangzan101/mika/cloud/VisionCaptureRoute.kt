package com.wangzan101.mika.cloud

/** The capture lock and window/lease inspections are independent of this one
 * OCR slot. No images on pre-34 display captures or local gesture rechecks. */
internal enum class VisionOcrLane {
    READ, ICONS_ONLY, UNAVAILABLE;

    companion object {
        fun select(busy: Boolean, sdk: Int, wantImage: Boolean, rebindIcons: Boolean) = when {
            !busy -> READ
            sdk >= 34 && (wantImage || rebindIcons) -> ICONS_ONLY
            else -> UNAVAILABLE
        }
    }
}

internal enum class VisionRouteAction { ALLOW_MULTIMODAL_SAFE_FRAME, BLOCK_PRIVATE_SURFACE }

internal data class VisionRouteDecision(
    val action: VisionRouteAction,
    val ocrAttached: Boolean,
) {
    val maxBytes: Int get() = VisualJpeg.MAX_BYTES

    /** Called only after the second window inspection agrees with the first. */
    fun encodeIfPresent(sdk: Int, wantImage: Boolean, rebindIcons: Boolean, tiles: Int, glyphs: Int,
                        encode: (Int) -> ByteArray?): ByteArray? {
        if (action != VisionRouteAction.ALLOW_MULTIMODAL_SAFE_FRAME || !wantImage || rebindIcons ||
            sdk < 34 || tiles < 0 || glyphs < 0 || tiles == 0 && glyphs == 0 ||
            !ocrAttached && tiles != 0) return null
        val bytes = encode(maxBytes) ?: return null
        if (bytes.size in 1..maxBytes && VisualJpeg.stripMetadata(bytes) == bytes.size) return bytes
        bytes.fill(0)
        return null
    }
}

internal fun decideVisionRoute(
    isSecureOrPrivate: Boolean,
    ocrSucceeded: Boolean,
    ocrLineCount: Int,
): VisionRouteDecision {
    if (isSecureOrPrivate) {
        return VisionRouteDecision(VisionRouteAction.BLOCK_PRIVATE_SURFACE, ocrAttached = false)
    }
    return VisionRouteDecision(
        action = VisionRouteAction.ALLOW_MULTIMODAL_SAFE_FRAME,
        ocrAttached = ocrSucceeded && ocrLineCount > 0,
    )
}
