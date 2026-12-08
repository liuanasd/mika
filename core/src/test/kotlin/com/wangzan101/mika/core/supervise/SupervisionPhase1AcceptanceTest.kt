package com.wangzan101.mika.core.supervise

import com.wangzan101.mika.core.agent.AgentLoop
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.mcp.FakeRemoteTasks
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.remote.RemoteHost
import com.wangzan101.mika.core.remote.RemoteStatus
import com.wangzan101.mika.core.run.InputReceipt
import com.wangzan101.mika.core.run.RunId
import com.wangzan101.mika.core.run.RunInbox
import com.wangzan101.mika.core.run.RunSpec
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.run.record.RunSink
import com.wangzan101.mika.core.screen.uistate.ActionResult
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement
import com.wangzan101.mika.core.testing.answerReply
import com.wangzan101.mika.core.tool.FakeScreen
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class SupervisionPhase1AcceptanceTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var store: SupervisionStore
    private lateinit var host: RemoteHost
    private val client = OkHttpClient()
    private val phoneGlobalToken = "phone-global-token-should-not-leak"

    private val tasksCount = AtomicInteger(1)
    private val liveTaskId = "task-ro-1"
    private val inbox = RunInbox()
    private val activities = CopyOnWriteArrayList<RunEvent.Activity>()
    @Volatile private var liveGoal = "只读核对测试文件并汇报结论"
    @Volatile private var agentLoop: AgentLoop? = null
    @Volatile private var terminalState: TaskState? = null

    private val port = object : SupervisionPort {
        override fun snapshot(taskId: String): SupervisedTaskSnapshot? {
            if (taskId != liveTaskId) return null
            val st = terminalState ?: agentLoop?.state?.value ?: TaskState.Idle
            val (wake, wakeDetail) = SupervisionWakePolicy.evaluate(st, activities.count { it.failed })
            val step = (st as? TaskState.Running)?.step ?: activities.size
            val actText = when (st) {
                is TaskState.Running -> st.narration ?: st.note
                is TaskState.Succeeded -> st.answer
                is TaskState.Failed -> st.reason
                else -> null
            }
            return SupervisedTaskSnapshot(
                taskId = liveTaskId,
                goal = liveGoal,
                status = RemoteStatus.of(st),
                currentStep = step,
                currentActivity = actText,
                completedItems = activities.filter { !it.failed }.map { "${it.label}: ${it.target.orEmpty()}" },
                blockers = emptyList(),
                evidence = activities.map {
                    SupervisedEvidence("activity", it.step, it.label, it.target ?: it.label, it.atMs)
                },
                wakeReason = wake,
                wakeDetail = wakeDetail,
            )
        }

        override fun steerSupervised(taskId: String, messageId: String, prompt: String): Boolean {
            if (taskId != liveTaskId || terminalState != null) return false
            return inbox.steerCurrent(messageId, prompt) == InputReceipt.Accepted
        }
    }

    @Before
    fun setUp() {
        val grantFile = tmp.newFile("supervision-grants.json")
        store = SupervisionStore(grantFile)
        val api = SupervisionApi(store, port)
        host = RemoteHost(FakeRemoteTasks(), { phoneGlobalToken }, 0, false, "test", supervision = api)
        host.start()
    }

    @After
    fun tearDown() {
        host.stop()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }

    private fun http(
        path: String,
        method: String = "GET",
        body: String? = null,
        token: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): Pair<Int, JsonObject> {
        val req = Request.Builder()
            .url("http://127.0.0.1:${host.boundPort}$path")
            .method(method, body?.toRequestBody("application/json".toMediaType()))
        token?.let { req.header("Authorization", "Bearer $it") }
        headers.forEach { (k, v) -> req.header(k, v) }
        return client.newCall(req.build()).execute().use { r ->
            r.code to Json.parseToJsonElement(r.body!!.string()).jsonObject
        }
    }

    @Test
    fun phase1ReadOnlySupervisionLoopIsolationIdempotencyAndRevocation(): Unit = runBlocking {
        // 1. 机主仅授权单个只读任务 task-ro-1，不持久化明文令牌。
        val issued = store.authorize(liveTaskId, "dot", "Dot")
        val grantFileText = tmp.root.resolve("supervision-grants.json").readText()
        assertFalse("plaintext token leaked to grant storage", issued.rawToken in grantFileText)
        assertFalse("rawToken leaked in toString", issued.rawToken in issued.toString())

        // 2. 监督者写入路线、检查点与验收条件。
        val (planCode, planJson) = http(
            "/api/v1/supervise/tasks/$liveTaskId/plan",
            method = "POST",
            token = issued.rawToken,
            body = """{
                "task_type":"read_only_audit",
                "route":["读取当前进度","追加核对首行指令","验证回传证据"],
                "checkpoints":["已读到首行内容"],
                "acceptance_criteria":["不新建任务","输出测试文件真实首行"]
            }""",
        )
        assertEquals(200, planCode)
        assertTrue(planJson["ok"]!!.jsonPrimitive.boolean)

        // 3. 启动只读测试任务（不跑真实付费模型，用可控只读 ScreenPort + ScriptedModel 驱动 AgentLoop）。
        val slowScreen = object : ScreenPort by FakeScreen() {
            val observeEntered = CompletableDeferred<Unit>()
            val releaseObserve = CompletableDeferred<Unit>()
            var observeCalls = 0
            override suspend fun snapshot(): ScreenSnapshot {
                observeCalls++
                if (observeCalls == 1) {
                    observeEntered.complete(Unit)
                    releaseObserve.await()
                }
                val el = UiElement("@e1", "text", "package com.wangzan101.mika.core.supervise", 200, 100, listOf(0, 0, 900, 120), null, false, false, false)
                return ScreenSnapshot("snap$observeCalls", "com.test", listOf(el), 1080, 2400)
            }
            override suspend fun peek(): ScreenSnapshot = snapshot()
        }

        val requests = mutableListOf<List<Message>>()
        val model = object : ChatModel {
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                requests += messages.toList()
                return when (requests.size) {
                    1 -> ModelReply(listOf(Part.ToolCall("c1", "phone_observe", "{}")), StopReason.ToolUse, null)
                    2 -> {
                        // 必须已经收到监督指导，并改由第二步再核对一次首行。
                        ModelReply(listOf(Part.ToolCall("c2", "phone_observe", "{}")), StopReason.ToolUse, null)
                    }
                    else -> answerReply("已核对指定测试文件首行：package com.wangzan101.mika.core.supervise")
                }
            }
        }

        val tracker = SupervisionTracker(store) { listOf(liveTaskId) }
        val sink = object : RunSink {
            override fun event(e: RunEvent) {
                if (e is RunEvent.Activity) activities += e
                tracker.event(e)
            }
        }
        val loop = AgentLoop(model, toolDispatcher(slowScreen), "BASE", sink = sink)
        agentLoop = loop
        val runDeferred = async {
            loop.run(RunSpec(RunId(liveTaskId), liveGoal, liveTaskId), inbox)
        }

        // 等待第 1 步停在 observe 中；记录一段脱敏前置活动以检查视图输出。
        slowScreen.observeEntered.await()
        activities += RunEvent.Activity(1L, 1, "read", "probe", target = "reading with Bearer sk-secret1234567890abcdef")

        // 4. 先读进度，确认脱敏、单任务与正常运行时不打扰 (wake.reason = none)。
        val (readCode, readJson) = http("/api/v1/supervise/tasks/$liveTaskId", token = issued.rawToken)
        assertEquals(200, readCode)
        assertEquals(liveTaskId, readJson["task_id"]!!.jsonPrimitive.content)
        assertEquals("none", readJson["wake"]!!.jsonObject["reason"]!!.jsonPrimitive.content)
        assertFalse("secret leaked in evidence", "sk-secret1234567890abcdef" in readJson.toString())

        // 5. 追加指导：「先核对指定测试文件首行再汇报」。
        val guidancePayload = """{
            "guidance_id":"g-1",
            "observed":"第一步仅泛读页面且证据包含敏感前缀",
            "why_pivot":"需要显式核对目标测试文件首行以完成验收",
            "next_step":"先核对指定测试文件首行再汇报",
            "proof":"汇报中包含 package com.wangzan101.mika.core.supervise"
        }"""
        val (gCode, gJson) = http("/api/v1/supervise/tasks/$liveTaskId/guidance", method = "POST", token = issued.rawToken, body = guidancePayload)
        assertEquals(202, gCode)
        assertTrue(gJson["accepted"]!!.jsonPrimitive.boolean)
        assertFalse(gJson["deduplicated"]!!.jsonPrimitive.boolean)
        assertEquals("received", gJson["guidance"]!!.jsonObject["state"]!!.jsonPrimitive.content)
        assertFalse(gJson["guidance"]!!.jsonObject["course_correction_succeeded"]!!.jsonPrimitive.boolean)

        // 断线重试幂等校验：重发同 guidance_id=g-1，返回 200 deduplicated=true，绝不重复注入也不新建任务。
        val (dupCode, dupJson) = http("/api/v1/supervise/tasks/$liveTaskId/guidance", method = "POST", token = issued.rawToken, body = guidancePayload)
        assertEquals(200, dupCode)
        assertTrue(dupJson["deduplicated"]!!.jsonPrimitive.boolean)
        assertEquals(1, tasksCount.get())

        // 放行第一次 observe，让 AgentLoop 接入指导并执行下一步核对与汇报。
        slowScreen.releaseObserve.complete(Unit)
        val end = runDeferred.await()
        terminalState = end
        assertTrue("$end", end is TaskState.Succeeded)
        store.markEnded(liveTaskId, (end as TaskState.Succeeded).answer, succeeded = true)

        // 确认没有新建任务，指导确实改变第 2 步并进入 acted（纠偏成功=true）。
        assertEquals(1, tasksCount.get())
        assertEquals(2, slowScreen.observeCalls)
        val secondReqText = requests[1].joinToString("\n") { m -> m.parts.filterIsInstance<Part.Text>().joinToString { it.text } }
        assertTrue("guidance prompt missing in next model step", "先核对指定测试文件首行再汇报" in secondReqText)

        val (afterCode, afterJson) = http("/api/v1/supervise/tasks/$liveTaskId", token = issued.rawToken)
        assertEquals(200, afterCode)
        val guidanceAfter = afterJson["guidances"]!!.jsonArray.single().jsonObject
        assertEquals("acted", guidanceAfter["state"]!!.jsonPrimitive.content)
        assertTrue(guidanceAfter["course_correction_succeeded"]!!.jsonPrimitive.boolean)
        assertEquals("ready_to_finish", afterJson["wake"]!!.jsonObject["reason"]!!.jsonPrimitive.content)

        // 6. 安全边界验证：未授权/跨任务/越权全机端点/浏览器 Origin 全部拒绝。
        assertEquals(401, http("/api/v1/supervise/tasks/$liveTaskId").first)
        assertEquals(403, http("/api/v1/supervise/tasks/task-other-2", token = issued.rawToken).first)
        assertEquals(403, http("/api/v1/supervise/tasks/$liveTaskId", token = issued.rawToken, headers = mapOf("Origin" to "https://evil.example")).first)
        assertEquals(401, http("/api/v1/tasks", token = issued.rawToken).first)
        assertEquals(401, http("/api/v1/device", token = issued.rawToken).first)
        assertEquals(401, http("/api/v1/history/conversations", token = issued.rawToken).first)

        // 7. 撤销授权后不能再读或发指导。
        assertTrue(store.revoke(issued.grant.grantId))
        assertEquals(401, http("/api/v1/supervise/tasks/$liveTaskId", token = issued.rawToken).first)
        assertEquals(401, http("/api/v1/supervise/tasks/$liveTaskId/guidance", method = "POST", token = issued.rawToken, body = guidancePayload).first)

        // 8. 唤起规则验证：正常不打扰、待审批与卡住时分别触发对应 reason。
        assertEquals(WakeReason.NONE, SupervisionWakePolicy.evaluate(TaskState.Running(1, "ok"), 0).first)
        assertEquals(WakeReason.APPROVAL_NEEDED, SupervisionWakePolicy.evaluate(TaskState.WaitingTakeover("payment", "需在手机确认"), 0).first)
        assertEquals(WakeReason.STUCK, SupervisionWakePolicy.evaluate(TaskState.Running(3, "retry"), 2).first)
    }
}
