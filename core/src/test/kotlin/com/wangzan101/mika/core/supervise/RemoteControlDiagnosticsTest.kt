package com.wangzan101.mika.core.supervise

import com.wangzan101.mika.core.agent.StepMetricsRecorder
import com.wangzan101.mika.core.remote.HttpRequest
import com.wangzan101.mika.core.run.DeviceTaskAdmission
import com.wangzan101.mika.core.run.record.ProcessExitLog
import com.wangzan101.mika.core.run.record.ProcessExitRecord
import java.io.File
import java.net.InetAddress
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RemoteControlDiagnosticsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun diagnosticsEndpointReturnsStepSummariesReplayCountsAndExitReasons() {
        val metricsFile = File(tmp.root, "step_metrics.jsonl")
        val exitFile = File(tmp.root, "process_exit_reasons.jsonl")
        val seenFile = File(tmp.root, "process_exit_seen.txt")
        val processStatus = tmp.newFile("proc_status")
        processStatus.writeText("VmHWM:\t571348 kB\nVmRSS:\t 182540 kB\n")

        val recorder = StepMetricsRecorder(clock = { 1000L }, onLine = { metricsFile.appendText(it + "\n") })
        recorder.recordReplaySteps("task-warm", 2, durationMs = 180L)
        recorder.startStep("task-warm", 1)
        recorder.markCapture(20L)
        recorder.markLlm(300L)
        recorder.markAction(50L)
        recorder.markWait(30L)
        recorder.setStepInfo(false, 0, 12, 0, 400, 50)
        recorder.endStep()
        metricsFile.appendText(recorder.summary("task-warm") + "\n")

        ProcessExitLog.appendNew(
            exitFile,
            seenFile,
            listOf(
                ProcessExitRecord(
                    pid = 4321,
                    processName = "com.wangzan101.mika",
                    reasonCode = 3,
                    reasonName = "LOW_MEMORY",
                    status = 0,
                    importance = 400,
                    pssKb = 102400,
                    rssKb = 150000,
                    timestampMs = 1700000000000L,
                    description = "lmkd killed background process",
                ),
            ),
        )

        val stubPort = object : RemoteControlPort {
            override fun globalPaused() = false
            override fun setGlobalPaused(paused: Boolean) = ControlActionResult.Ok("ok")
            override fun models() = emptyList<ControlModelOption>()
            override fun switchModel(configId: String, conversationId: String?) = ControlActionResult.Ok("ok")
            override fun conversations(limit: Int) = emptyList<ControlConversationSummary>()
            override fun conversationDetail(conversationId: String, from: Int, limit: Int) = null
            override fun createConversation(title: String?) = "c1"
            override fun runningSnapshots() = emptyList<SupervisedTaskSnapshot>()
            override fun taskSnapshot(taskId: String) = null
            override fun startTask(goal: String, conversationId: String?, modelConfigId: String?, requestId: String?) =
                ControlStartResult.Rejected(DeviceTaskAdmission.BUSY_CODE, DeviceTaskAdmission.BUSY_MESSAGE, 409)
            override fun steerTask(taskId: String, text: String, messageId: String) = false
            override fun pauseTask(taskId: String) = ControlActionResult.Ok("ok")
            override fun resumeTask(taskId: String, checkpointPrompt: String?) = ControlActionResult.Ok("ok")
            override fun cancelTask(taskId: String) = ControlActionResult.Ok("ok")
            override fun restartTask(taskId: String, prompt: String) = ControlStartResult.Rejected("unused", "unused")
            override fun answerTask(taskId: String, text: String) = ControlActionResult.Ok("ok")
            override fun toolOptions() = emptyList<ControlToolOption>()
            override fun setToolOption(key: String, value: String) = ControlActionResult.Ok("ok")
            override fun diagnostics(limit: Int): JsonObject =
                DiagnosticsReader.buildReport(
                    metricsFile,
                    exitFile,
                    limit = limit,
                    extra = mapOf(
                        "app_version" to JsonPrimitive("0.5.2"),
                        "rss_kb" to JsonPrimitive(DiagnosticsReader.processRssKb(processStatus)),
                    ),
                )
        }

        val api = RemoteControlApi(stubPort, SupervisionStore())
        val req = HttpRequest(
            method = "GET",
            path = "/api/v1/control/diagnostics",
            query = "limit=10",
            headers = emptyMap(),
            body = ByteArray(0),
            remote = InetAddress.getLoopbackAddress(),
        )
        val resp = api.handle(req)
        assertEquals(200, resp.status)

        val body = Json.parseToJsonElement(resp.body.toString(Charsets.UTF_8)).jsonObject
        assertEquals("0.5.2", body["app_version"]?.jsonPrimitive?.content)
        assertEquals(182540L, body["rss_kb"]?.jsonPrimitive?.long)
        assertEquals(true, body["step_metrics_file_exists"]?.jsonPrimitive?.content?.toBoolean())
        assertEquals(true, body["process_exit_file_exists"]?.jsonPrimitive?.content?.toBoolean())

        val summaries = body["task_summaries"]!!.jsonArray
        assertEquals(1, summaries.size)
        val s0 = summaries[0].jsonObject
        assertEquals("task-warm", s0["taskId"]?.jsonPrimitive?.content)
        assertEquals(1, s0["llm_steps"]?.jsonPrimitive?.int)
        assertEquals(2, s0["replay_steps"]?.jsonPrimitive?.int)
        assertEquals(3, s0["total_steps"]?.jsonPrimitive?.int)
        assertEquals(580L, s0["total_ms"]?.jsonPrimitive?.long)
        assertEquals(280L, s0["device_ms"]?.jsonPrimitive?.long)

        val exits = body["process_exit_reasons"]!!.jsonArray
        assertEquals(1, exits.size)
        assertEquals("LOW_MEMORY", exits[0].jsonObject["reason"]?.jsonPrimitive?.content)

        // POST must be rejected with 405 Method Not Allowed (read-only endpoint)
        val postReq = HttpRequest(
            method = "POST",
            path = "/api/v1/control/diagnostics",
            query = "",
            headers = emptyMap(),
            body = ByteArray(0),
            remote = InetAddress.getLoopbackAddress(),
        )
        val postResp = api.handle(postReq)
        assertEquals(405, postResp.status)

        val rejected = api.handle(HttpRequest(
            method = "POST",
            path = "/api/v1/control/tasks",
            query = "",
            headers = mapOf("content-type" to "application/json"),
            body = """{"goal":"open settings"}""".toByteArray(),
            remote = InetAddress.getLoopbackAddress(),
        ))
        assertEquals(409, rejected.status)
        val error = Json.parseToJsonElement(rejected.body.toString(Charsets.UTF_8)).jsonObject["error"]!!.jsonObject
        assertEquals("DEVICE_BUSY", error["code"]?.jsonPrimitive?.content)
    }
}
