package com.wangzan101.mika.core.cap.phone

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.tool.ArgError
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.tool.SubActions
import com.wangzan101.mika.core.tool.ToolExecution
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PhoneRunWaitArgsTest {
    @Test fun waitWithoutTargetTextPerformsPureTimedDelay() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        dispatcher.ctx.sub = SubActions { call ->
            if (call.name == "phone_list_elements") {
                ToolExecution(buildJsonObject {
                    put("ok", true)
                    put("elements", kotlinx.serialization.json.JsonArray(emptyList()))
                })
            } else {
                ToolExecution(buildJsonObject { put("ok", true) })
            }
        }
        val json = """{"commands":[{"op":"wait","timeoutMs":20},{"op":"wait","seconds":0}]}"""
        val res = PhoneRun.execute(Args(PhoneRun.def, Json.parseToJsonElement(json).jsonObject), dispatcher.ctx).content
        assertEquals("true", res["ok"]!!.jsonPrimitive.content)
        assertEquals(2, res["completed"]!!.jsonPrimitive.content.toInt())
        val steps = res["steps"]!!.jsonArray
        assertEquals("wait", steps[0].jsonObject["op"]!!.jsonPrimitive.content)
        assertEquals("true", steps[0].jsonObject["ok"]!!.jsonPrimitive.content)
    }

    @Test fun waitAcceptsTargetAliasAndAssertStillRequiresText() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        dispatcher.ctx.sub = SubActions { call ->
            if (call.name == "phone_list_elements") {
                ToolExecution(buildJsonObject {
                    put("ok", true)
                    put("elements", kotlinx.serialization.json.JsonArray(emptyList()))
                })
            } else {
                ToolExecution(buildJsonObject { put("ok", true) })
            }
        }

        val badAssert = """{"commands":[{"op":"assert"}]}"""
        try {
            PhoneRun.execute(Args(PhoneRun.def, Json.parseToJsonElement(badAssert).jsonObject), dispatcher.ctx)
            fail("Expected ArgError for assert without targetText")
        } catch (e: ArgError) {
            assertTrue(e.message!!.contains("targetText"))
        }

        val waitTargetAlias = """{"commands":[{"op":"wait","target":"加载中","present":false,"timeoutMs":10}]}"""
        val waitRes = PhoneRun.execute(Args(PhoneRun.def, Json.parseToJsonElement(waitTargetAlias).jsonObject), dispatcher.ctx).content
        assertEquals("true", waitRes["ok"]!!.jsonPrimitive.content)
        assertEquals(1, waitRes["completed"]!!.jsonPrimitive.content.toInt())
    }
}
