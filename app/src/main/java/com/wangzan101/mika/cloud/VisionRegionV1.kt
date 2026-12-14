package com.wangzan101.mika.cloud

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put

/** C08 currently only captures a sanitized crop of the default display (id 0).
 * Neither L1 nor OCR-only L3, including a retry, negotiates image coordinates. */
internal fun JsonObjectBuilder.putPlanPerception(jpeg: String?, cropDisplay: Int?) {
    put("perception_level", if (jpeg != null) "L2" else if (cropDisplay != null) "L3" else "L1")
    if (jpeg != null) {
        require(jpeg.isNotBlank() && cropDisplay == 0)
        put("image_base64", jpeg)
    }
}

internal data class VisionRegion(
    val displayId: Int, val xMin: Int, val yMin: Int, val xMax: Int, val yMax: Int, val confidence: Double,
) {
    fun fits(display: Int, bounds: List<Int>): Boolean =
        displayId == display && bounds.size == 4 && xMin >= bounds[0] && yMin >= bounds[1] &&
            xMax <= bounds[2] && yMax <= bounds[3]

    companion object {
        private val fields = setOf("display_id", "x_min", "y_min", "x_max", "y_max", "confidence")

        fun decode(reply: JsonObject, offered: Boolean, cropDisplay: Int?): VisionRegion? {
            val box = reply["vision_region"] ?: return null
            require(offered && cropDisplay == 0) { "VISION_REGION_NOT_OFFERED" }
            require(reply["action_type"] in setOf(JsonPrimitive("tap"), JsonPrimitive("long_press")))
            require(box is JsonObject && box.keys == fields)
            fun number(key: String): String {
                val value = box[key]
                require(value is JsonPrimitive && !value.isString)
                return value.content
            }
            val region = VisionRegion(
                displayId = number("display_id").toInt(),
                xMin = number("x_min").toInt(), yMin = number("y_min").toInt(),
                xMax = number("x_max").toInt(), yMax = number("y_max").toInt(),
                confidence = number("confidence").toDouble(),
            )
            require(region.displayId == cropDisplay && region.xMin in 0..999 && region.xMax in (region.xMin + 1)..1000 &&
                region.yMin in 0..999 && region.yMax in (region.yMin + 1)..1000 &&
                region.confidence in 0.35..1.0) { "INVALID_VISION_REGION" }
            return region
        }
    }
}

/** v4.4 C08-2: inverse-map a validated vision_region_v1 normalized [0,1000] box to
 * the target display's physical pixel centre using the real crop rect. Never dispatch
 * raw model pixels; the box must first pass relay validateVisionRegionV1. */
internal fun mapNormalizedRegionToDisplayPx(
    xMin: Int, yMin: Int, xMax: Int, yMax: Int,
    cropLeft: Int, cropTop: Int, cropWidth: Int, cropHeight: Int,
): Pair<Float, Float> {
    require(xMin in 0..999 && xMax in (xMin + 1)..1000) { "INVALID_X_REGION" }
    require(yMin in 0..999 && yMax in (yMin + 1)..1000) { "INVALID_Y_REGION" }
    require(cropWidth > 0 && cropHeight > 0) { "INVALID_CROP" }
    // A half-open crop has size-1 intervals between physical pixel centers.
    // Preserve half-unit centers; round to the nearest pixel exactly once.
    fun center(origin: Int, size: Int, lo: Int, hi: Int): Float =
        (origin + ((lo + hi) * (size - 1L) + 1000L) / 2000L).toFloat()
    return center(cropLeft, cropWidth, xMin, xMax) to center(cropTop, cropHeight, yMin, yMax)
}
