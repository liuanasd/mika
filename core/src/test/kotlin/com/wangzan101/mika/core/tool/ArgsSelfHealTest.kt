package com.wangzan101.mika.core.tool

import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelErrors
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class ArgsSelfHealTest {
    private fun argsOf(vararg entries: Pair<String, kotlinx.serialization.json.JsonElement>) = Args(
        ToolDef(
            "phone_tap",
            "tap",
            mapOf(
                "x" to JsonObject(emptyMap()),
                "y" to JsonObject(emptyMap()),
                "count" to JsonObject(emptyMap()),
                "confirm" to JsonObject(emptyMap()),
            ),
            listOf("x", "y"),
        ),
        JsonObject(entries.toMap()),
    )

    @Test
    fun parsesNumericStringsAndFloatsWithoutClampingInvalidTargets() {
        val a = argsOf(
            "x" to JsonPrimitive("512"),
            "y" to JsonPrimitive(998.6),
            "confirm" to JsonPrimitive("true"),
        )
        assertEquals(512, a.coord("x"))
        assertEquals(999, a.coord("y"))
        assertEquals(true, a.bool("confirm", default = false))

        for (value in listOf(JsonPrimitive("-15"), JsonPrimitive(1250.4), JsonArray(listOf(JsonPrimitive(-20), JsonPrimitive(200))))) {
            val args = argsOf("x" to value, "y" to JsonPrimitive(0))
            assertEquals("x", assertThrows(ArgError::class.java) { args.coord("x") }.field)
        }
    }

    @Test
    fun parsesIntListFromStrings() {
        val a = argsOf(
            "x" to JsonPrimitive(100),
            "y" to JsonPrimitive(200),
            "count" to JsonArray(listOf(JsonPrimitive("50"), JsonPrimitive(1200))),
        )
        assertEquals(listOf(50, 1200), a.intList("count", min = 1, max = 5))
    }

    @Test
    fun invalidResultCarriesFieldAndScreenDimensions() {
        val res = invalid(ArgError("x", "must be a number"), viewport = 1080 to 2400)
        assertEquals(JsonPrimitive(false), res.content["ok"])
        assertEquals(JsonPrimitive("invalid_arguments"), res.content["error"])
        assertEquals(JsonPrimitive("x"), res.content["field"])
        val msg = (res.content["message"] as JsonPrimitive).content
        assertTrue(msg.contains("1080×2400"))
    }

    @Test
    fun modelErrors408And499AreTransient() {
        assertTrue(ModelErrors.transient(ModelError.Server(408)))
        assertTrue(ModelErrors.transient(ModelError.Server(499)))
        assertFalse(ModelErrors.transient(ModelError.Server(400)))
    }
}
