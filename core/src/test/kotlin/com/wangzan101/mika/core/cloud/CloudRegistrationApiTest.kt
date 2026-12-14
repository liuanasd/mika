package com.wangzan101.mika.core.cloud

import java.util.Base64
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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
            assertEquals("unit.invalid", request.url.host)
            assertNull(request.header("Authorization"))
            val buffer = Buffer()
            request.body!!.writeTo(buffer)
            val fields = CloudWorkflow.wire.parseToJsonElement(buffer.readUtf8()) as JsonObject
            assertEquals(JsonPrimitive(fingerprint), fields["fingerprint"])
            assertEquals(JsonPrimitive(Base64.getEncoder().encodeToString(key)), fields["public_key"])
            if (request.url.encodedPath.endsWith("register")) assertEquals(JsonPrimitive(challenge), fields["challenge"])
        }
    }

    @Test fun onlyEnrollmentGoesDirectAndOnlyCarriesPublicProof() = runTest {
        val sent = mutableListOf<Request>()
        var credentialReads = 0
        val client = CloudApi(fingerprint, 89, { credentialReads++; "test-credential" },
            http = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                sent.add(request)
                val data = when (request.url.encodedPath) {
                    "/api/v1/auth/challenge" -> """{"challenge":"$challenge"}"""
                    "/api/v1/auth/register" -> """{"deviceToken":"$token","deviceId":"dev_abc"}"""
                    "/api/v1/auth/device" -> """{"device_id":"dev_abc"}"""
                    else -> """{"versionCode":89,"versionName":"dev","min_supported_versionCode":80,"release_notes":"","apk_download_url":"https://unit.invalid/a"}"""
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                    .message("test").body(data.toResponseBody("application/json".toMediaType())).build()
            }.build())
        client.registerDevice(key, client.deviceChallenge(key), byteArrayOf(9))
        assertEquals(0, credentialReads)
        val direct = "https://mika-relay.tail049c43.ts.net/api/v1/auth"
        assertEquals(listOf("$direct/challenge", "$direct/register"), sent.map { it.url.toString() })
        for (request in sent) {
            assertEquals("POST", request.method)
            assertEquals(setOf("Accept", "X-Mika-Version-Code"), request.headers.names())
            val bytes = Buffer()
            request.body!!.writeTo(bytes)
            val body = bytes.readUtf8()
            assertFalse(body.contains("test-credential"))
            val fields = CloudWorkflow.wire.parseToJsonElement(body) as JsonObject
            val expected = if (request.url.encodedPath.endsWith("/challenge")) setOf("public_key", "fingerprint")
                else setOf("public_key", "fingerprint", "challenge", "signature")
            assertEquals(expected, fields.keys)
        }
        assertEquals("dev_abc", client.device().id)
        assertEquals(89, client.latest().versionCode)
        assertEquals("${CloudApi.DEFAULT_BASE}/api/v1/auth/device", sent[2].url.toString())
        assertEquals("Bearer test-credential", sent[2].header("Authorization"))
        assertEquals("${CloudApi.DEFAULT_BASE}/api/v1/app/latest", sent[3].url.toString())
        assertNull(sent[3].header("Authorization"))
    }

    @Test fun enrollmentTransportDoesNotReplayProofOnRedirectOrHttpAuthDemand() = runTest {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", server.url("/unexpected")))
            server.enqueue(MockResponse().setResponseCode(401).setHeader("WWW-Authenticate", "Basic realm=fixture"))
            server.enqueue(MockResponse().setResponseCode(500))
            val client = CloudApi(fingerprint, 89, { error("no bearer allowed") },
                http = OkHttpClient.Builder().followRedirects(true).authenticator { _, response ->
                    response.request.newBuilder().header("Authorization", "unexpected").build()
                }.addInterceptor { chain ->
                    // A local transport fixture exercises OkHttp's actual follow-up policy.
                    val request = chain.request()
                    chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
                }.build())
            for (status in listOf(307, 401)) {
                val error = runCatching { client.registerDevice(key, nonce, byteArrayOf(9)) }.exceptionOrNull()
                assertEquals(status, (error as CloudHttpError).status)
            }
            assertEquals(2, server.requestCount)
            repeat(2) { assertNull(server.takeRequest().getHeader("Authorization")) }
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
