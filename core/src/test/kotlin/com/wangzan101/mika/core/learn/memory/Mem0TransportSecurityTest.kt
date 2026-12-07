package com.wangzan101.mika.core.learn.memory

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class Mem0TransportSecurityTest {
    private val transport = OkHttpMem0Transport(
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            check(request.url.isHttps)
            check(request.url.username.isEmpty() && request.url.password.isEmpty())
            check(request.header("Authorization") == "Token test-token")
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("{}".toResponseBody())
                .build()
        }.build(),
    )

    @Test fun cleartextAndEmbeddedCredentialsAreRejectedBeforeTransport() {
        assertThrows(IllegalArgumentException::class.java) {
            transport.request("GET", "http://memory.example/v1/memories/", "test-token", null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            transport.request("GET", "https://name:pass@memory.example/v1/memories/", "test-token", null)
        }
    }

    @Test fun ordinaryHttpsRequestStillCarriesAuthorization() {
        val result = transport.request("GET", "https://memory.example/v1/memories/", "test-token", null)
        assertEquals(200, result.code)
        assertEquals("{}", result.body)
    }
}
