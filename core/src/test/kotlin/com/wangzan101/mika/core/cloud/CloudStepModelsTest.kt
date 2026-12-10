package com.wangzan101.mika.core.cloud

import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudStepModelsTest {
    private val observe = ToolSpec("phone_observe", "Read the current phone screen", """{"type":"object"}""")
    private val shell = ToolSpec("shell_exec", "Run a shell process", """{"type":"object"}""")

    @Test fun stepOnlyCarriesAllowedHistoryAndToolSpecifications() = runTest {
        val models = CloudStepModels { role, messages, tools ->
            assertEquals("planner", role)
            assertEquals(listOf("user", "assistant", "tool"), messages.map { it.jsonObject["role"]!!.jsonPrimitive.content })
            val messageText = messages.toString()
            assertTrue(messageText.contains("ordinary task input"))
            for (secret in listOf("client system prompt", "system role secret", "private reasoning", "forbidden arguments", "orphan result")) {
                assertFalse(secret, messageText.contains(secret))
            }
            assertEquals("phone_observe", tools.single().jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
            callReply("phone_observe")
        }
        val history = listOf(
            Message(Role.System, listOf(Part.Text("system role secret")), Author.Mika),
            Message(Role.User, listOf(Part.Text("ordinary task input")), Author.User),
            Message(Role.Assistant, listOf(
                Part.Thinking("private reasoning", "private provider tag"),
                Part.ToolCall("allowed", "phone_observe", "{}"),
                Part.ToolCall("invalid", "shell_exec", "forbidden arguments"),
            ), Author.Mika),
            Message(Role.Tool, listOf(
                Part.ToolResult("allowed", "{}", false), Part.ToolResult("invalid", "orphan result", true),
            ), Author.Mika),
        )
        val result = models.planner.complete("client system prompt", history, listOf(observe, shell))
        assertEquals(StopReason.ToolUse, result.stopReason)
        assertEquals("phone_observe", result.parts.filterIsInstance<Part.ToolCall>().single().name)
        assertEquals(71, result.usage?.inputTokens)
        assertTrue(result.parts.none { it is Part.Thinking })
    }

    @Test fun visionRequiresAnImageAndFastCorrectionIsSingleUse() = runTest {
        val observed = mutableListOf<String>()
        val models = CloudStepModels { role, _, _ -> observed += role; textReply }
        val text = Message(Role.User, listOf(Part.Text("look at this")), Author.User)
        val image = text.copy(parts = text.parts + Part.Image("AQID", "image/jpeg"))
        models.useFastForNextRequest()
        models.planner.complete("", listOf(image), emptyList())
        models.planner.complete("", listOf(text), emptyList())
        models.planner.complete("", listOf(text), emptyList())
        models.fast.complete("", listOf(text), emptyList())
        models.vision.complete("", listOf(text), emptyList())
        assertEquals(listOf("vision", "fast", "planner", "fast", "planner"), observed)
    }

    @Test fun responseToolMustBeAllowedAndOffered() = runTest {
        for (name in listOf("shell_exec", "phone_tap")) {
            val model = CloudStepModels { _, _, _ -> callReply(name) }.planner
            val error = runCatching { model.complete("", emptyList(), listOf(observe)) }.exceptionOrNull()
            assertTrue(error is ModelError.BadResponse)
            assertTrue(error!!.message.orEmpty().contains("STEP_TOOL_NOT_ALLOWED"))
        }
    }

    private fun callReply(name: String) = """
        {"choices":[{"message":{"content":null,"reasoning_content":"discarded","tool_calls":[
          {"id":"call_test","type":"function","function":{"name":"$name","arguments":"{}"}}]},
          "finish_reason":"tool_calls"}],"usage":{"prompt_tokens":71,"completion_tokens":8}}
    """.trimIndent()

    private val textReply = """{"choices":[{"message":{"content":"read"},"finish_reason":"stop"}]}"""
}
