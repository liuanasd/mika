package com.wangzan101.mika.core.cap.computesandbox

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.tool.ActionPass
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.model.Part
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComputeSandboxToolsTest {
    @Test
    fun pairingUriRoundTripAndValidation() {
        val rawPem = "-----BEGIN OPENSSH PRIVATE KEY-----\nabc123\n-----END OPENSSH PRIVATE KEY-----"
        val orig = SandboxPairingPayload(
            host = "203.0.113.42",
            sshPort = 2222,
            username = "aura-tunnel",
            remoteDaemonPort = 18765,
            bearerToken = "tok-0123456789abcdef",
            privateKeyPem = rawPem,
            hostFingerprint = "SHA256:abcdef123456",
        )
        val uri = SandboxPairingUri.encode(orig)
        assertTrue(uri.startsWith("aura-sandbox://v1?"))
        val parsed = SandboxPairingUri.parse(uri).getOrThrow()
        assertEquals("203.0.113.42", parsed.host)
        assertEquals(2222, parsed.sshPort)
        assertEquals("aura-tunnel", parsed.username)
        assertEquals(18765, parsed.remoteDaemonPort)
        assertEquals("tok-0123456789abcdef", parsed.bearerToken)
        assertTrue(parsed.privateKeyPem.contains("BEGIN OPENSSH PRIVATE KEY"))
        assertEquals("SHA256:abcdef123456", parsed.hostFingerprint)

        assertTrue(SandboxPairingUri.parse("https://invalid.example").isFailure)
        assertTrue(SandboxPairingUri.parse("aura-sandbox://v1?h=1.2.3.4&t=short").isFailure)
    }

    @Test
    fun computeToolsHiddenWhenDisabledOrUnhealthy() {
        val dispatcherDisabled = toolDispatcher(FakeScreen(), computeSandbox = DisabledProvider)
        val disabledNames = dispatcherDisabled.offeredNow().map { it.name }.toSet()
        assertFalse("sandbox_exec" in disabledNames)
        assertFalse("sandbox_write_file" in disabledNames)
        assertFalse("sandbox_read_file" in disabledNames)

        val unhealthyProvider = HttpCloudSandboxProvider(
            baseUrlProvider = { "https://example.invalid" },
            tokenProvider = { "tok-1234567890123456" },
            enabledAndHealthyCheck = { false },
        )
        val dispatcherUnhealthy = toolDispatcher(FakeScreen(), computeSandbox = unhealthyProvider)
        val unhealthyNames = dispatcherUnhealthy.offeredNow().map { it.name }.toSet()
        assertFalse("sandbox_exec" in unhealthyNames)
    }

    @Test
    fun computeToolsVisibleAndExecuteAsyncPollWhenHealthy() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(202)
                .setBody("""{"ok":false,"task_id":"t-99","status":"running"}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"ok":true,"task_id":"t-99","status":"completed","stdout":"hello-vps\n","stderr":"","exit_code":0,"timed_out":false,"duration_ms":25}"""),
        )
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val provider = HttpCloudSandboxProvider(
                baseUrlProvider = { baseUrl },
                tokenProvider = { "token-valid-12345678" },
                enabledAndHealthyCheck = { true },
            )
            val dispatcher = toolDispatcher(FakeScreen(), computeSandbox = provider)
            val names = dispatcher.offeredNow().map { it.name }.toSet()
            assertTrue("sandbox_exec" in names)
            assertTrue("sandbox_write_file" in names)
            assertTrue("sandbox_read_file" in names)

            val res = dispatcher.execute(
                Part.ToolCall("c1", "sandbox_exec", """{"command":"echo hello-vps"}"""),
                ActionPass(),
            )
            assertEquals("true", res.content["ok"]?.jsonPrimitive?.content)
            assertEquals("hello-vps\n", res.content["stdout"]?.jsonPrimitive?.content)
            assertEquals(JsonPrimitive(0), res.content["exit_code"])

            val req1 = server.takeRequest()
            assertEquals("Bearer token-valid-12345678", req1.getHeader("Authorization"))
            assertEquals("/exec", req1.path)
            val req2 = server.takeRequest()
            assertEquals("/tasks/t-99", req2.path)
        } finally {
            server.shutdown()
        }
    }
}
