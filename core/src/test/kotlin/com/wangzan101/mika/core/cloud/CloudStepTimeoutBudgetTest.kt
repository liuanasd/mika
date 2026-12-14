package com.wangzan101.mika.core.cloud

import com.wangzan101.mika.core.agent.MODEL_WAIT_IDLE_MS
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudStepTimeoutBudgetTest {
    private data class Budget(val connect: Int, val write: Int, val read: Int, val call: Long, val connection: String?)

    @Test fun onlyModelStepHasHeadroomBeforeTheIdleWatchdog() = runBlocking {
        val budgets = ConcurrentHashMap<String, Budget>()
        // Local application interceptor: no DNS, socket or relay is involved.
        val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).addInterceptor { chain ->
            budgets[chain.request().url.encodedPath] = Budget(chain.connectTimeoutMillis(), chain.writeTimeoutMillis(), chain.readTimeoutMillis(),
                TimeUnit.NANOSECONDS.toMillis(chain.call().timeout().timeoutNanos()), chain.request().header("Connection"))
            val (code, body) = when (chain.request().url.encodedPath) {
                "/api/v1/tasks/state" -> 200 to """{"task_id":"task","status":"RUNNING"}"""
                "/api/v1/tasks/dispatch" -> 201 to
                    """{"task_id":"task","workflow_id":"workflow","workflow_version":1,"status":"QUEUED","remaining_tasks":4}"""
                else -> 200 to "{}"
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(code).message("OK").body(body.toResponseBody()).build()
        }.build()
        val api = CloudApi("test", 1, { "test" }, base = "https://relay.invalid/", http = http)
        api.step("task", "planner", JsonArray(emptyList()), JsonArray(emptyList()))
        api.setPaused("task", false)
        assertEquals("task", api.dispatchReceipt("workflow", "fixture", "req_1")?.taskId)
        val step = budgets.getValue("/api/v1/agent/step")
        assertEquals(Budget(10_000, 15_000, 22_000, 24_000L, "close"), step)
        assertTrue(2 * step.call < MODEL_WAIT_IDLE_MS)
        // Control decisions use a tighter deadline than ordinary dispatch requests.
        assertEquals(Budget(20_000, 60_000, 50_000, 7_000L, null), budgets.getValue("/api/v1/tasks/state"))
        assertEquals(Budget(20_000, 60_000, 50_000, 55_000L, null), budgets.getValue("/api/v1/tasks/dispatch"))

        // Plan v2 steps need readTimeout > 65s to cover the 50s Relay inference budget + failover/proxy margin.
        val planApi = CloudApi("test", 1, { "test" }, http = http)
        planApi.planV2(kotlinx.serialization.json.buildJsonObject {})
        val planStep = budgets.getValue("/api/v1/agent/step")
        assertTrue("planV2 readTimeout must exceed 65s, got ${planStep.read}", planStep.read > 65_000)
        assertEquals(Budget(10_000, 15_000, 75_000, 85_000L, "close"), planStep)
    }

    @Test fun transientFailureAndNextStepAttemptGetDifferentTcpConnectionsWithoutDrainingNormalPool() {
        val normal = OkHttpClient.Builder().protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)).build()
        val step = normal.forCloudStep()
        assertEquals(listOf(Protocol.HTTP_1_1), step.protocols)
        assertEquals(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1), normal.protocols)
        assertNotSame(normal.connectionPool, step.connectionPool)
        MockWebServer().use { server ->
            for (status in listOf(200, 503, 200, 200)) server.enqueue(MockResponse().setResponseCode(status).setBody("test"))
            server.start()
            fun call(client: OkHttpClient): Int = client.newCall(Request.Builder().url(server.url("/")).build()).execute().use {
                it.body!!.string()
                it.code
            }
            assertEquals(200, call(normal))
            assertEquals(503, call(step))
            assertEquals(200, call(step))
            assertEquals(200, call(normal))
            // MockWebServer numbers requests from zero on each accepted TCP connection.
            assertEquals(listOf(0, 0, 0, 1), List(4) { checkNotNull(server.takeRequest(3, TimeUnit.SECONDS)).sequenceNumber })
        }
    }
}
