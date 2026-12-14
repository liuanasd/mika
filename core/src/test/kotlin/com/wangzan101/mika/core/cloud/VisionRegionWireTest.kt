package com.wangzan101.mika.core.cloud

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class VisionRegionWireTest {
    private fun frame(image: Boolean = true) = buildJsonObject {
        put("task_id", "task_1")
        put("step", 1)
        put("perception_level", if (image) "L2" else "L3")
        if (image) put("image_base64", "AQI=")
    }

    private val legacy = """{"task_id":"task_1","step":1,"action_type":"tap","target_ref":"e1"}"""
    private val boxed = legacy.dropLast(1) +
        ""","vision_region":{"display_id":0,"x_min":10,"x_max":15,"y_min":20,"y_max":30,"confidence":0.9}}"""

    private fun api(result: String, echo: List<String>, sse: Boolean, seen: (Request) -> Unit = {}) =
        CloudApi("b".repeat(64), 89, { "fixture" }, http = OkHttpClient.Builder().addInterceptor { chain ->
            seen(chain.request())
            val type = if (sse) "text/event-stream" else "application/json"
            val data = if (sse) "event: result\ndata: {\"step_index\":1,\"result\":$result}\n\n" else result
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                .message("test").header("Content-Type", type)
                .apply { echo.forEach { addHeader("X-Mika-Vision-Region", it) } }
                .body(data.toResponseBody(type.toMediaType())).build()
        }.build())

    @Test fun legacyRelaySeesUnchangedJSONAndMayReturnRefsWithoutEcho() = runTest {
        val requests = mutableListOf<Request>()
        for (sse in listOf(false, true)) {
            val reply = api(legacy, emptyList(), sse) { requests.add(it) }.planV2(frame())
            assertEquals(JsonPrimitive("e1"), reply["target_ref"])
            assertFalse("vision_region" in reply)
        }
        assertEquals(2, requests.size)
        for (request in requests) {
            assertEquals(listOf("v1"), request.headers("X-Mika-Vision-Region"))
            assertEquals(listOf("L2"), request.headers("X-Mika-Perception"))
            val buffer = Buffer()
            request.body!!.writeTo(buffer)
            val sent = CloudWorkflow.wire.parseToJsonElement(buffer.readUtf8()) as JsonObject
            assertEquals(frame(), sent)
            assertFalse("vision_region_v1" in sent)
        }
    }

    @Test fun onlyAnExactSingleEchoAllowsBoxesForBothWireFormats() = runTest {
        for (sse in listOf(false, true)) {
            val accepted = api(boxed, listOf("v1"), sse).planV2(frame())
            assertTrue("vision_region" in accepted)
            for (echo in listOf(emptyList(), listOf("v2"), listOf("v1", "v1"), listOf("v1, v1"))) {
                val error = runCatching { api(boxed, echo, sse).planV2(frame()) }.exceptionOrNull()
                assertEquals("VISION_REGION_NOT_NEGOTIATED", (error as? CloudHttpError)?.code)
            }
        }
    }

    @Test fun ocrAndScreenQuestionsNeverOfferGestureBoxes() = runTest {
        val requests = mutableListOf<Request>()
        val error = runCatching {
            api(boxed, listOf("v1"), true) { requests.add(it) }.planV2(frame(image = false))
        }.exceptionOrNull()
        assertEquals("VISION_REGION_NOT_NEGOTIATED", (error as? CloudHttpError)?.code)
        val id = "a".repeat(32)
        val reply = api("""{"frame_id":"$id","answer":"ok"}""", emptyList(), false) { requests.add(it) }
            .screenQuestionV33(buildJsonObject {
                put("frame_id", id)
                put("screen_question", "label")
                put("perception_level", "L2")
                put("image_base64", "AQI=")
            })
        assertEquals("ok", reply)
        assertEquals(2, requests.size)
        assertTrue(requests.all { it.headers("X-Mika-Vision-Region").isEmpty() })
    }
}
