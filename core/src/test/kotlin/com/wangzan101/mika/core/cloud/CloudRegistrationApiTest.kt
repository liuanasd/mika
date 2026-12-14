package com.wangzan101.mika.core.cloud

import java.util.Base64
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class CloudRegistrationApiTest {
    private val fingerprint = "b".repeat(64)
    private val nonce = ByteArray(32) { it.toByte() }
    private val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(nonce)
    private val token = "A".repeat(43)
    private val key = byteArrayOf(4, 5, 6)

    private fun api(data: String, status: Int = 200, seen: (Request) -> Unit = {}) =
        CloudApi(fingerprint, 89, { "never-send" }, base = "https://unit.invalid",
            http = OkHttpClient.Builder().addInterceptor { chain ->
                seen(chain.request())
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status)
                    .message("test").body(data.toResponseBody("application/json".toMediaType())).build()
            }.build())

    @Test fun enrollmentUsesOneInstallFingerprintWithoutPriorBearer() = runTest {
        val sent = mutableListOf<Request>()
        val raw = api("""{"challenge":"$challenge"}""") { sent.add(it) }.deviceChallenge(key)
        assertArrayEquals(nonce, raw)
        val binding = api("""{"deviceToken":"$token","deviceId":"dev_abc"}""") { sent.add(it) }
            .registerDevice(key, raw, byteArrayOf(9))
        assertEquals(token to "dev_abc", binding)
        assertEquals(listOf("/api/v1/auth/challenge", "/api/v1/auth/register"), sent.map { it.url.encodedPath })
        for (request in sent) {
            assertNull(request.header("Authorization"))
            val buffer = Buffer()
            request.body!!.writeTo(buffer)
            val fields = CloudWorkflow.wire.parseToJsonElement(buffer.readUtf8()) as JsonObject
            assertEquals(JsonPrimitive(fingerprint), fields["fingerprint"])
            assertEquals(JsonPrimitive(Base64.getEncoder().encodeToString(key)), fields["public_key"])
            if (request.url.encodedPath.endsWith("register")) assertEquals(JsonPrimitive(challenge), fields["challenge"])
        }
    }

    @Test fun invalidNonceAndCredentialFieldsAreRejectedWithoutDecoderText() = runTest {
        for (value in listOf("null", "123", "{}", "[]", "\"AA\"", "\"${"X".repeat(43)}\"")) {
            val failure = runCatching { api("""{"challenge":$value}""").deviceChallenge(key) }.exceptionOrNull()
            assertEquals("INVALID_REGISTRATION_REPLY", failure?.message)
        }
        for (body in listOf("""{"deviceToken":"$token","deviceId":null}""",
            """{"deviceToken":${"1".repeat(43)},"deviceId":"dev_abc"}""", """{"deviceToken":"$token""")) {
            val failure = runCatching { api(body).registerDevice(key, nonce, byteArrayOf(9)) }.exceptionOrNull()
            assertEquals("INVALID_REGISTRATION_REPLY", failure?.message)
        }
    }

    @Test fun conflictAndThrottlePreserveRelayStatusAndCode() = runTest {
        for ((status, reason) in listOf(429 to "RATE_LIMITED", 409 to "DEVICE_FINGERPRINT_BOUND")) {
            val backend = api("""{"error":{"code":"$reason"}}""", status)
            val failure = runCatching { backend.registerDevice(key, nonce, byteArrayOf(9)) }.exceptionOrNull()
            assertEquals(status, (failure as CloudHttpError).status)
            assertEquals(reason, failure.code)
        }
    }
}
