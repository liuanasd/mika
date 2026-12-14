package com.wangzan101.mika.cloud

import com.wangzan101.mika.core.cloud.CloudActiveTask
import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.core.cloud.CloudDevice
import com.wangzan101.mika.core.cloud.cancelResidual
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ResidualStopTest {
    private val task = "task_" + "a".repeat(32)
    private val unconfirmed = "RESIDUAL_END_UNCONFIRMED"

    // Real dashboard action and CloudApi cancellation/readback, local wire
    // only. No service, device operation, real wish or user data.
    private fun stop(effect: String?, changedEpoch: Boolean = false) = runBlocking {
        val field = effect?.let { ""","side_effect_state":"$it"""" }.orEmpty()
        val busy = """{"device_id":"d","lock_state":"BUSY","lock_epoch":4,"active_task":{"task_id":"$task","status":"RUNNING"$field}}"""
        val replies = listOf(
            busy,
            if (changedEpoch) busy.replace(":4,", ":5,") else busy,
            """{"control_only":true,"relay_status":"RUNNING","status":"CONTROL_ONLY","step":2,"task_id":"$task"}""",
            """{"task_id":"$task","state":"CANCELLED","step":2}""",
            """{"control_only":true,"status":"CANCELLED","step":2,"task_id":"$task"}""",
            """{"device_id":"d","lock_state":"FREE","lock_epoch":5,"active_task":null}""",
        )
        val requests = mutableListOf<String>()
        val api = CloudApi("local", 89, { "unit" }, http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request.method + " " + request.url.encodedPath.removePrefix("/api/v1/")
            if (request.method == "POST") {
                val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                assertEquals("v2", request.header("X-Mika-Plan"))
                assertTrue(body.contains(""""state":"CANCELLED"""") && !body.contains("action_id"))
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("test")
                .header("X-Mika-Lock", "v1")
                .body(replies[requests.lastIndex].toResponseBody("application/json".toMediaType())).build()
        }.build())
        val observed = api.deviceWithLock("unit")
        val message = stopResidualFromDashboard(checkNotNull(observed.activeTask), observed, { id, account ->
            assertEquals(task, id)
            val proof = api.cancelResidual(checkNotNull(account)) { api.deviceWithLock("unit") }
            if (proof == null) unconfirmed else null
        }, { it })
        val read = listOf("GET auth/device", "GET auth/device")
        if (changedEpoch) {
            assertEquals(read, requests)
            assertEquals(unconfirmed, message)
        } else {
            assertEquals(read + listOf("GET tasks/status", "POST tasks/state", "GET tasks/status", "GET auth/device"), requests)
            assertTrue(message.contains("未自动重试") && message.contains("核实"))
        }
    }

    @Test fun conflictThenReceiptOnlyPollsStatusWithoutAnotherTicket() = runTest {
        val cursor = V2PlanRecovery(task, 0L) { 100L }
        val cp = "cp_" + "d".repeat(32)
        val state = """{"task_id":"$task","state":"RUNNING","checkpoint_mode":"RECEIPT","checkpoint_id":"$cp","goal_revision_id":1,"step":2}"""
        val issued = Json.parseToJsonElement(state).jsonObject
        cursor.accept(Json.parseToJsonElement(state.replace(cp, "cp_" + "c".repeat(32))
            .replace("step\":2", "step\":1")).jsonObject, 1, false, 10L)
        cursor.accept(issued, 2, false, 20L)
        val expiry = cursor.expires
        val polls = mutableListOf<String>()
        var updates = 0
        val api = CloudApi("local", 89, { "unit" }, http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            assertEquals("v2", req.header("X-Mika-Plan"))
            assertEquals("/api/v1/tasks/state", req.url.encodedPath)
            assertEquals("POST", req.method)
            polls += Buffer().also { req.body!!.writeTo(it) }.readUtf8()
            val conflict = polls.size == 1
            val body = if (conflict) """{"error":{"code":"PLAN_CHANGED_OR_EXPIRED"}}""" else state
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(if (conflict) 409 else 200)
                .message("test").body(body.toResponseBody("application/json".toMediaType())).build()
        }.build())
        val result = cursor.status(api, expiry, { polls.size < 3 }) { updates++ }
        assertEquals(1, updates)
        assertEquals("RECEIPT", result.mode)
        assertEquals("RUNNING", result.state)
        assertEquals(2, result.step)
        assertEquals(cp, cursor.checkpoint)
        assertEquals(expiry, cursor.expires)
        assertEquals(List(2) { """{"task_id":"$task","state":"STATUS"}""" }, polls)
        // Reconstructing a fresh cursor cannot recover a second-step grant.
        val fresh = V2PlanRecovery(task, 100L) { 100L }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { fresh.accept(issued, 2, false) }
        assertTrue(fresh.checkpoint.isEmpty())
    }

    @Test fun unknownCancelsOnlyAndDoesNotReissue() = stop("UNKNOWN")

    @Test fun currentTicketNeverProvesTheWholeTaskWasUnissued() {
        for (effect in listOf("NOT_ISSUED", "NO_CHANGE", "VERIFIED", null)) stop(effect)
    }

    @Test fun changedEpochCannotEvenCancel() = stop("UNKNOWN", changedEpoch = true)

    @Test fun legacyOrMismatchedHolderHasNoStopOrRetryAuthority() = runBlocking {
        val holder = CloudActiveTask(task, "RUNNING", "UNKNOWN")
        val valid = CloudDevice("d", activeTask = holder, lockState = "BUSY", lockEpoch = 4)
        for (account in listOf(null, valid.copy(lockEpoch = null), valid.copy(lockState = "UNKNOWN"),
            valid.copy(activeTask = holder.copy(taskId = "other")), valid.copy(activeTask = null))) {
            val message = stopResidualFromDashboard(holder, account, { _, _ -> error("unexpected stop") }, { it })
            assertEquals(unconfirmed, message)
        }
    }
}
