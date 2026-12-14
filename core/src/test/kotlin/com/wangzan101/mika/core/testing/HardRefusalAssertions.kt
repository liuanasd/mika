package com.wangzan101.mika.core.testing

import com.wangzan101.mika.core.safety.gate.SensitiveReason
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/** No ordinary confirmation may authorize or replay a classified action (B03.2). */
internal fun JsonObject.assertHardRefusal(reason: SensitiveReason) {
    assertEquals(JsonPrimitive(false), get("ok"))
    assertEquals(JsonPrimitive("approval_unavailable"), get("error"))
    assertEquals(JsonPrimitive(false), get("executed"))
    assertEquals(JsonPrimitive(false), get("counts_as_failure"))
    assertEquals(JsonPrimitive(false), get("recoverable"))
    assertEquals(JsonPrimitive("other"), get("action"))
    assertEquals(JsonPrimitive(reason.name), get("matched"))
    val message = getValue("message").jsonPrimitive.content
    assertTrue(message, "user must handle it manually" in message)
    assertFalse(message, "request_confirmation" in message)
}
