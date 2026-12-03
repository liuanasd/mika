package com.wangzan101.mika.core.net

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class EndpointLatencyProbeTest {
    private lateinit var server: MockWebServer

    @Before fun setUp() {
        server = MockWebServer().also { it.start() }
    }

    @After fun tearDown() {
        server.shutdown()
    }

    @Test fun normalizesBaseUrlsForSafeReadOnlyProbing() {
        assertEquals("https://api.example.com/v1/models", EndpointLatencyProbe.normalizeProbeUrl("https://api.example.com/v1"))
        assertEquals("https://api.example.com/v1/models", EndpointLatencyProbe.normalizeProbeUrl("https://api.example.com/v1/"))
        assertEquals(
            "https://api.example.com/v1/models",
            EndpointLatencyProbe.normalizeProbeUrl("https://api.example.com/v1/chat/completions"),
        )
        assertEquals("https://api.example.com/health", EndpointLatencyProbe.normalizeProbeUrl("https://api.example.com/health"))
    }

    @Test fun probeMeasuresColdAndWarmKeepAliveConnectionReuse() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"unauthorized"}"""))
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"unauthorized"}"""))

        val client = NetProxy { "" }.client()
        val report = EndpointLatencyProbe.probe(client, server.url("/v1").toString())

        assertTrue(report.cold.reachable)
        assertEquals(401, report.cold.httpCode)
        assertNotNull(report.warm)
        assertTrue(report.warm!!.reachable)
        assertTrue("Second probe should reuse keep-alive connection", report.warm!!.reusedConnection)
        assertTrue(report.summaryLine().contains("复用"))
        assertEquals(2, server.requestCount)
    }

    @Test fun diagnoseExplainsLatencyBucketsClearly() {
        val fast = EndpointLatencyProbe.Sample(2, 10, 20, 45, 77, 200, false, "http/1.1")
        val fastWarm = EndpointLatencyProbe.Sample(0, 0, 0, 35, 36, 200, true, "http/1.1")
        assertTrue(EndpointLatencyProbe.diagnose(fast, fastWarm).contains("网络极快"))

        val slowWarm = EndpointLatencyProbe.Sample(0, 0, 0, 950, 960, 200, true, "http/1.1")
        assertTrue(EndpointLatencyProbe.diagnose(fast, slowWarm).contains("丢包"))

        val invalid = EndpointLatencyProbe.probe(NetProxy { "" }.client(), "not-a-url")
        assertFalse(invalid.cold.reachable)
        assertTrue(invalid.diagnosis.contains("无效") || invalid.diagnosis.contains("无法连通") || invalid.diagnosis.contains("有效"))
    }
}
