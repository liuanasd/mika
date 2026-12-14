package com.wangzan101.mika.core.cloud

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class CloudReceiptApiTest {
    private val fixture = """{"task_id":"task_1","workflow_id":"workflow_1","workflow_version":3,"status":"QUEUED","remaining_tasks":4,"input":"do-not-store"}"""
    private fun api(status: Int = 200, data: String = fixture, seen: (Request) -> Unit = {}) =
        CloudApi("test-device", 80, { "unit-session" }, base = "https://unit.invalid",
            http = OkHttpClient.Builder().addInterceptor { chain ->
                seen(chain.request())
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status)
                    .message("test").body(data.toResponseBody("application/json".toMediaType())).build()
            }.build())

    @Test fun acceptsOnlyReceiptMetadataAndMatchingWorkflow() = runTest {
        val seen = mutableListOf<Request>()
        val receipt = api(201, seen = { seen.add(it) }).dispatchReceipt("workflow_1","fixture", "req_1")!!
        assertEquals("task_1", receipt.taskId)
        assertEquals(3, receipt.workflowVersion)
        assertEquals("QUEUED", receipt.status)
        assertFalse(CloudWorkflow.wire.encodeToString(receipt).contains("do-not-store"))
        assertEquals("POST", seen.single().method)
        assertNull(api(201).dispatchReceipt("different", "", "req_2"))
    }

    // taskStatus uses a real OkHttp callback and a 6s deadline; virtual time can expire before the callback.
    @Test fun readsOnlyExplicitIdPerDeviceAndRejectsMismatchedResponse() = runBlocking {
        val seen = mutableListOf<Request>()
        val api = api(seen = { seen.add(it) })
        assertEquals("task_1", api.taskStatus("task_1").taskId)
        val request = seen.single()
        assertEquals("GET", request.method); assertEquals("/api/v1/tasks/status", request.url.encodedPath)
        assertEquals("task_1", request.url.queryParameter("task_id")); assertEquals("test-device", request.header("X-Mika-Device-Fingerprint"))
        assertEquals("Bearer unit-session", request.header("Authorization"))
        assertTrue(runCatching { api.taskStatus("other") }.isFailure)
        val count = seen.size
        assertTrue(runCatching { api.taskStatus("bad/?q=x") }.isFailure)
        assertEquals(count, seen.size)
    }

    @Test fun unavailableStatusIsNotTurnedIntoAResultAndMalformedAcceptedReceiptIsNotRetried() = runBlocking {
        val error = runCatching { api(404, """{"code":"TASK_NOT_FOUND"}""").taskStatus("task_1") }.exceptionOrNull()
        assertEquals(404, (error as CloudHttpError).status)
        var attempts = 0
        assertNull(api(201, """{"accepted":true}""") { attempts++ }.dispatchReceipt("workflow_1", "", "req_1"))
        assertEquals(1, attempts)
    }
}
