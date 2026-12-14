package com.wangzan101.mika.core.cloud

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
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
import java.io.IOException

class ResidualLockTest {
    private val task = "task_" + "1".repeat(32)
    private val busy = """{"device_id":"d","lock_state":"BUSY","lock_epoch":4,"active_task":{"task_id":"$task","status":"RUNNING","side_effect_state":"UNKNOWN"}}"""
    private val free = """{"device_id":"d","lock_state":"FREE","lock_epoch":5,"active_task":null}"""
    private val holder = decodeDeviceLock(busy, true)
    private val live = """{"control_only":true,"relay_status":"RUNNING","status":"CONTROL_ONLY","step":3,"task_id":"$task"}"""
    private val post = """{"task_id":"$task","state":"CANCELLED","step":3}"""
    private val ended = """{"control_only":true,"status":"CANCELLED","step":3,"task_id":"$task"}"""
    private val stop = """"stop_receipt":{"scope":"RELAY_TASK_ONLY","device_fence":"UNVERIFIED","in_flight_outcome":"UNKNOWN"}"""
    private val legacy = """"task_id":"$task","workflow_id":"general_explore","workflow_version":2"""
    private val legacyPost = """{"task_id":"$task","status":"CANCELLED","lock_epoch":5,$stop}"""
    private val legacyEnded = """{$legacy,"status":"CANCELLED",$stop}"""

    private data class Reply(val body: String, val code: Int = 200, val echo: Boolean = true)

    private class Wire(vararg replies: Reply, version: Int = 89) {
        val sent = mutableListOf<Request>()
        val api = CloudApi("unit-device", version, { "unit-session" }, http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                sent.add(req)
                val next = replies.getOrNull(sent.lastIndex) ?: throw IOException("Unexpected request")
                if (next.code == 0) throw IOException("Lost response")
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("test").code(next.code)
                    .apply { if (next.echo && req.header("X-Mika-Lock") != null) header("X-Mika-Lock", "v1") }
                    .body(next.body.toResponseBody("application/json".toMediaType())).build()
            }.build())

        suspend fun attempt(observed: CloudDevice) = api.cancelResidual(observed) { api.deviceWithLock("unit-session") }

        fun assertSingleCancel(task: String, plan: Boolean) {
            assertEquals(listOf("auth/device", "tasks/status", "tasks/state", "tasks/status", "auth/device"),
                sent.map { it.url.encodedPath.removePrefix("/api/v1/") })
            assertTrue(sent.all { it.header("Authorization") == "Bearer unit-session" })
            assertTrue(sent.filter { it.url.encodedPath.endsWith("status") }.all {
                it.method == "GET" && it.url.querySize == 1 && it.url.queryParameter("task_id") == task &&
                    it.header("X-Mika-Lock") == "v1" && it.header("X-Mika-Plan") == null
            })
            assertTrue(sent.filter { it.url.encodedPath.endsWith("device") }.all { it.header("X-Mika-Lock") == "v1" })
            val call = sent.single { it.method == "POST" }
            assertEquals("v1", call.header("X-Mika-Lock"))
            assertEquals(if (plan) "v2" else null, call.header("X-Mika-Plan"))
            val raw = Buffer().also { call.body!!.writeTo(it) }.readUtf8()
            val obj = CloudWorkflow.wire.parseToJsonElement(raw) as JsonObject
            assertEquals(JsonPrimitive(task), obj["task_id"])
            assertEquals(JsonPrimitive(4), obj["expected_lock_epoch"])
            assertEquals(JsonPrimitive("CANCELLED"), obj[if (plan) "state" else "status"])
            assertFalse((obj["cancel_idempotency_key"] as JsonPrimitive).content.isBlank())
        }
    }

    @Test fun upgradeLookupOnlyNegotiatesForTheApprovedClientAndNeverForHistory() = runBlocking {
        for (version in listOf(88, 89, 90)) {
            val wire = Wire(Reply(live), Reply(legacyEnded), version = version)
            assertEquals("RUNNING", wire.api.residualStatus(task).status)
            assertEquals("CANCELLED", wire.api.taskStatus(task).status)
            assertEquals(if (version == 89) "v1" else null, wire.sent.first().header("X-Mika-Lock"))
            assertNull(wire.sent.last().header("X-Mika-Lock"))
            assertEquals(2, wire.sent.size)
        }
    }

    @Test fun planRequiresTerminalReadBackWithoutCreatingLegacyReceipt() = runBlocking {
        val wire = Wire(Reply(busy), Reply(live), Reply(post), Reply(ended), Reply(free))
        val proof = checkNotNull(wire.attempt(holder))
        assertNull(proof.legacyReceipt)
        assertEquals("FREE", proof.account.lockState)
        wire.assertSingleCancel(task, true)
    }

    @Test fun legacyQueuedAndCutoverUseTheirOwnWorkflowEvenForPlanShapedTaskIds() = runBlocking {
        for (queued in listOf(true, false)) {
            val account = if (queued) busy.replace("RUNNING", "QUEUED") else busy
            val source = if (queued) """{$legacy,"status":"QUEUED"}"""
                else """{$legacy,"status":"CONTROL_ONLY","control_only":true,"relay_status":"RUNNING"}"""
            val wire = Wire(Reply(account), Reply(source), Reply(legacyPost, echo = false), Reply(legacyEnded), Reply(free))
            val proof = checkNotNull(wire.attempt(decodeDeviceLock(account, true)))
            assertEquals(CloudTaskReceipt(task, "general_explore", 2, "CANCELLED"), proof.legacyReceipt)
            wire.assertSingleCancel(task, false)
        }
    }

    @Test fun holderOrEpochChangeBeforePostNeverCancelsAReplacement() = runBlocking {
        for (account in listOf(busy.replace(task, "replacement"), busy.replace(":4,", ":9,"),
            busy.replace("RUNNING", "PAUSED_FOR_HUMAN"), busy.replace("\"d\"", "\"other\""), free)) {
            val wire = Wire(Reply(account))
            assertNull(wire.attempt(holder))
            assertEquals("GET", wire.sent.single().method)
        }
        val missing = Wire()
        assertNull(missing.api.cancelResidual(holder) { null })
        assertNull(missing.attempt(holder.copy(lockEpoch = null)))
        assertTrue(missing.sent.isEmpty())
    }

    @Test fun ambiguousOrMismatchedStatusCannotRouteAnOperation() = runBlocking {
        for (reply in listOf(Reply("{}"), Reply(live.replace(task, "other")), Reply(live.replace("RUNNING", "PAUSED_FOR_HUMAN")),
            Reply(live.replace("\"step\":3", "\"step\":3,\"workflow_version\":2")), Reply(ended), Reply("", 404))) {
            val wire = Wire(Reply(busy), reply)
            assertNull(wire.attempt(holder))
            assertEquals(listOf("GET", "GET"), wire.sent.map { it.method })
        }
    }

    @Test fun newHolderStaleGenerationOrWrongAccountAfterPostNeverMeansFree() = runBlocking {
        for (last in listOf(Reply(busy), Reply(busy.replace(task, "another")), Reply(busy.replace(":4,", ":5,")),
            Reply(free.replace(":5,", ":4,")), Reply(free.replace(":5,", ":9,")), Reply(free.replace("\"d\"", "\"other\"")),
            Reply(free, echo = false), Reply(free.replace("FREE", "UNKNOWN")))) {
            val wire = Wire(Reply(busy), Reply(live), Reply(post), Reply(ended), last)
            assertNull(wire.attempt(holder))
            wire.assertSingleCancel(task, true)
        }
    }

    @Test fun explicitNullAndHttp200AreMandatoryEvenAfterBothReceipts() = runBlocking {
        for (last in listOf(Reply("{}"), Reply(free.replace(",\"active_task\":null", "")),
            Reply(free.replace("null", "{}")), Reply(free.replace(":5,", ":\"5\",")),
            Reply(free.replace("null", "{},\"active_task\":null")), Reply(free, 503), Reply("", 0))) {
            val wire = Wire(Reply(busy), Reply(live), Reply(post), Reply(ended), last)
            assertTrue(runCatching { wire.attempt(holder) }.isFailure)
            wire.assertSingleCancel(task, true)
        }
    }

    @Test fun unknownPostOnlyReconcilesEvenWhenTheNextAccountIsFree() = runBlocking {
        for (reply in listOf(Reply("", 0), Reply("", 503), Reply("{}", 409), Reply("null"), Reply("{}"),
            Reply(post.replace(task, "other")), Reply(post.replace("CANCELLED", "FAILED")),
            Reply(post.replace(":3", ":3,\"step\":3")), Reply(legacyPost))) {
            val wire = Wire(Reply(busy), Reply(live), reply, Reply(ended), Reply(free))
            assertNull(wire.attempt(holder))
            wire.assertSingleCancel(task, true)
        }
    }

    @Test fun planTombstoneOrOtherTerminalStateIsInsufficient() = runBlocking {
        for (read in listOf(Reply("", 404), Reply("", 0), Reply(live), Reply(ended.replace("CANCELLED", "VERIFIED_DONE")),
            Reply(ended.replace(task, "other")), Reply(ended.replace(":3", ":7")), Reply(legacyEnded))) {
            val wire = Wire(Reply(busy), Reply(live), Reply(post), read, Reply(free))
            assertNull(wire.attempt(holder))
            wire.assertSingleCancel(task, true)
        }
    }

    @Test fun legacyReceiptRequiresMatchingEpochWorkflowAndRelayScope() = runBlocking {
        for ((accepted, after) in listOf(legacyPost.replace(":5,", ":6,") to legacyEnded,
            legacyPost.replace("RELAY_TASK_ONLY", "DEVICE") to legacyEnded,
            legacyPost to legacyEnded.replace("general_explore", "other"), legacyPost to ended)) {
            val wire = Wire(Reply(busy), Reply("""{$legacy,"status":"RUNNING"}"""), Reply(accepted), Reply(after), Reply(free))
            assertNull(wire.attempt(holder))
            wire.assertSingleCancel(task, false)
        }
    }

    @Test fun legacyReadsDoNotGrantAuthorityAndCoroutineCancellationPropagates() = runBlocking {
        for (version in listOf(88, 89)) {
            val wire = Wire(Reply(busy, echo = false), version = version)
            val account = wire.api.deviceWithLock("unit-session")
            assertEquals("d", account.id)
            assertEquals("UNKNOWN", account.lockState)
            assertNull(account.lockEpoch)
            assertNull(wire.attempt(account))
            assertEquals(if (version == 88) null else "v1", wire.sent.single().header("X-Mika-Lock"))
        }
        val wire = Wire()
        val cancelled = runCatching { wire.api.cancelResidual(holder) { throw CancellationException() } }.exceptionOrNull()
        assertTrue(cancelled is CancellationException)
        assertTrue(wire.sent.isEmpty())
    }
}
