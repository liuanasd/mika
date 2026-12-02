package com.wangzan101.mika.core.model

import com.wangzan101.mika.core.agent.StopRules
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException

class SelfHostedLiteLlmAndQwenTest {

    @Test fun litellmInputTooLongMapsToContextTooLongForAutoCompression() {
        val body = """{"error":{"message":"litellm.BadRequestError: Input too long: 8795 tokens exceeds the 7800-token limit (llama-server context is 8192). Please shorten the prompt","type":"invalid_request_error"}}"""
        val err = ModelHttp.openAiError(400, null, body, "kaggle-qwen3-coder-30b")
        assertTrue("Expected ContextTooLong, got: $err", err is ModelError.ContextTooLong)
    }

    @Test fun litellmHttp200Sse408TimeoutMapsToRetryableNetworkTimeout() {
        val frame = """{"error":{"message":"litellm.Timeout: APITimeoutError - Request timed out. Error_str: Timeout on reading data from socket","type":"invalid_request_error","param":null,"code":"408"}}"""
        val root = Json.parseToJsonElement(frame).jsonObject
        val err = ModelHttp.streamError(root)
        assertTrue("Expected retryable ModelError.Network, got: $err", err is ModelError.Network)
        assertTrue((err as ModelError.Network).cause is SocketTimeoutException)
        val userMsg = StopRules.modelFailed(err).reason
        assertTrue("Expected clear timeout explanation in: $userMsg", userMsg.contains("超时"))
    }

    @Test fun server502PreservesGatewayErrorDetail() {
        val err = ModelHttp.openAiError(502, null, """{"error":{"message":"upstream kaggle tunnel closed"}}""", "kaggle-qwen3-coder-30b")
        assertTrue(err is ModelError.Server)
        val server = err as ModelError.Server
        assertEquals(502, server.status)
        assertTrue(server.detail.orEmpty().contains("kaggle tunnel closed"))
        val userMsg = StopRules.modelFailed(server).reason
        assertTrue(userMsg.contains("502") && userMsg.contains("kaggle tunnel closed"))
    }

    @Test fun qwen3CoderXmlToolCallIsRepairedToRealToolCall() {
        val raw = """
            我先查看当前屏幕。
            <tool_call>
            <function=phone_observe>
            <parameter=reason>查看当前屏幕内容</parameter>
            </function>
            </tool_call>
        """.trimIndent()
        val repaired = LeakedToolMarkup.repair(ModelReply(listOf(Part.Text(raw)), StopReason.EndTurn, null))
        assertEquals(StopReason.ToolUse, repaired.stopReason)
        val call = repaired.parts.filterIsInstance<Part.ToolCall>().single()
        assertEquals("phone_observe", call.name)
        assertTrue(call.argsJson.contains("查看当前屏幕内容"))
    }

    @Test fun emptySseReplyFromSelfHostedProxyThrowsRetryable502InsteadOfSilentEmpty() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"id\":\"1\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"),
        )
        server.start()
        try {
            val model = OpenAiCompatModel(
                baseUrl = server.url("/v1").toString(),
                apiKey = "test-key",
                model = "kaggle-qwen3-coder-30b",
                capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 32_768, reasoning = true),
                http = OkHttpClient(),
            )
            val thrown = runCatching {
                model.completeStreaming("sys", listOf(Message(Role.User, listOf(Part.Text("hi")), Author.User)), emptyList()) {}
            }.exceptionOrNull()
            assertTrue("Expected retryable ModelError.Server(502), got: $thrown", thrown is ModelError.Server)
            assertEquals(502, (thrown as ModelError.Server).status)
            assertTrue(thrown.detail.orEmpty().contains("空响应"))
        } finally {
            server.shutdown()
        }
    }

    @Test fun stopRulesNoAnswerGivesClearDiagnosisWhenModelOnlyThoughtOrTruncated() {
        val truncated = StopRules.noAnswer("kaggle-qwen3-coder-30b", StopReason.MaxTokens, thinkingChars = 1200)
        assertTrue(truncated.reason.contains("kaggle-qwen3-coder-30b"))
        assertTrue(truncated.reason.contains("截断"))
        assertTrue(truncated.reason.contains("1200"))

        val thinkingOnly = StopRules.noAnswer("kaggle-qwen3-coder-30b", StopReason.EndTurn, thinkingChars = 540)
        assertTrue(thinkingOnly.reason.contains("仅输出了思考过程"))
        assertTrue(thinkingOnly.reason.contains("540"))
    }
}
