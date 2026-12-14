package com.wangzan101.mika.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VisionRegionNegotiationTest {
    private val valid = """{"display_id":0,"x_min":100,"y_min":200,"x_max":300,"y_max":400,"confidence":0.9}"""
    private fun reply(box: String = valid, action: String = "tap") = Json.parseToJsonElement(
        """{"action_type":"$action","target_ref":"e1","vision_region":$box}"""
    ).jsonObject

    @Test
    fun onlyPhysicalL2OffersBoxesAndOcrRetryWithdrawsThem() {
        val l1 = buildJsonObject { putPlanPerception(null, null) }
        val l2 = buildJsonObject { putPlanPerception("encoded", 0) }
        val l3 = buildJsonObject { putPlanPerception(null, 0) }
        assertEquals(JsonPrimitive("L2"), l2["perception_level"])
        assertEquals(setOf("perception_level", "image_base64"), l2.keys)
        assertEquals(JsonPrimitive("encoded"), l2["image_base64"])
        assertEquals(JsonPrimitive("L1"), l1["perception_level"])
        assertEquals(JsonPrimitive("L3"), l3["perception_level"])
        for (textOnly in listOf(l1, l3)) {
            assertFalse("vision_region_v1" in textOnly || "image_base64" in textOnly)
        }
        for (display in listOf(null, 2)) {
            assertThrows(IllegalArgumentException::class.java) { buildJsonObject { putPlanPerception("encoded", display) } }
        }
    }

    @Test
    fun aCropAloneIsNotNegotiationAndAbsentBoxIsCompatible() {
        assertNull(VisionRegion.decode(buildJsonObject {}, false, 0))
        assertNull(VisionRegion.decode(buildJsonObject {}, true, 0))
        assertThrows(IllegalArgumentException::class.java) { VisionRegion.decode(reply(), false, 0) }
        assertThrows(IllegalArgumentException::class.java) { VisionRegion.decode(reply(), true, null) }
        assertThrows(IllegalArgumentException::class.java) { VisionRegion.decode(reply(), true, 3) }
    }

    @Test
    fun boxMustStillBindToTheSameFreshTargetAndDisplay() {
        for (action in listOf("tap", "long_press")) {
            val box = requireNotNull(VisionRegion.decode(reply(action = action), true, 0))
            assertTrue(box.fits(0, listOf(100, 200, 300, 400)))
            assertFalse(box.fits(1, listOf(100, 200, 300, 400)))
            assertFalse(box.fits(0, listOf(101, 200, 300, 400)))
            assertFalse(box.fits(0, emptyList()))
            assertEquals(220f to 630f, mapNormalizedRegionToDisplayPx(
                box.xMin, box.yMin, box.xMax, box.yMax, 20, 30, 1000, 2000,
            ))
        }
    }

    @Test
    fun rejectMalformedBoundsWrongDisplayAndNonBoxActions() {
        for (box in listOf(
            "null", "42", valid.replace("100", "100.1"), valid.replace("100", "\"100\""),
            valid.replace("100", "300"), valid.replace("400", "1001"), valid.replace("0.9", "0.34"),
            valid.replace("\"display_id\":0,", ""), valid.replace("\"display_id\":0", "\"display_id\":1"),
            valid.replace("\"display_id\":0", "\"display_id\":0,\"extra\":1"),
        )) {
            assertThrows(IllegalArgumentException::class.java) { VisionRegion.decode(reply(box), true, 0) }
        }
        for (action in listOf("swipe", "finish", "input_text", "back")) {
            assertThrows(IllegalArgumentException::class.java) { VisionRegion.decode(reply(action = action), true, 0) }
        }
    }

    @Test
    fun centerRoundsOnceAcrossInclusivePixelsOfAnOffsetHalfOpenCrop() {
        // x=942/1000, y=100/1000. Truncating size*x gives (1017,204)
        // instead of (1016,205) before adding the crop origin.
        assertEquals(1036f to 235f, mapNormalizedRegionToDisplayPx(
            920, 80, 964, 120, 20, 30, 1080, 2048,
        ))
        // Keep the half-unit center, then round the final pixel, never twice.
        assertEquals(501f to 6f, mapNormalizedRegionToDisplayPx(
            500, 0, 501, 1000, 0, 6, 1001, 1,
        ))
        assertEquals(1449f to 19f, mapNormalizedRegionToDisplayPx(
            999, 999, 1000, 1000, 11, 10, 1440, 10,
        ))
    }
}
