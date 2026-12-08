package com.wangzan101.mika.supervise

import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.agent.ToolCallSummary
import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.supervise.SupervisionApi
import com.wangzan101.mika.core.supervise.SupervisionStore
import com.wangzan101.mika.core.supervise.WakeReason
import com.wangzan101.mika.core.remote.HttpRequest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class AndroidSupervisionPortTest {
    @Test
    fun snapshotsAreSingleTaskIsolatedRedactedAndWakeAccurate() {
        val acts = listOf(
            RunEvent.Activity(100L, 1, "read", "read", target = "token Bearer sk-live1234567890abcdef", failed = false),
            RunEvent.Activity(200L, 2, "act", "click", effect = "retry fail 1", failed = true),
            RunEvent.Activity(300L, 2, "act", "click", effect = "retry fail 2", failed = true),
        )
        val live = AndroidSupervisionPort.fromLiveState("local-conv-1", "核对日志", TaskState.Running(2, "查看第2步"), acts)
        assertEquals("local-conv-1", live.taskId)
        assertEquals(WakeReason.STUCK, live.wakeReason)

        val store = SupervisionStore()
        val grant = store.authorize("local-conv-1", "dot", "Dot")
        val viewJson = store.viewOf(live).toJson().toString()
        assertFalse("secret must be redacted", "sk-live1234567890abcdef" in viewJson)
        assertTrue("***" in viewJson)

        val api = SupervisionApi(
            store,
            AndroidSupervisionPort(
                runs = { emptyList() },
                remoteTask = { null },
                conversationExists = { it == "local-conv-1" },
                latestTurn = { id ->
                    if (id == "local-conv-1") Turn("核对日志", "已输出测试首行", "succeeded", toolCalls = listOf(ToolCallSummary("read_file", 15L, false)))
                    else null
                },
            ),
        )

        // 手机本地已完成对话若获单任务授权，仅可读该任务；未授权任务与整机其它对话一律被拒绝。
        val okRes = api.handle(
            HttpRequest(
                method = "GET",
                path = "/api/v1/supervise/tasks/local-conv-1",
                headers = mapOf("authorization" to "Bearer ${grant.rawToken}"),
                body = ByteArray(0),
                remote = InetAddress.getLoopbackAddress(),
            ),
        )
        assertEquals(200, okRes.status)
        val okObj = Json.parseToJsonElement(okRes.body.toString(Charsets.UTF_8)).jsonObject
        assertEquals("done", okObj["status"]!!.jsonPrimitive.content)

        val otherRes = api.handle(
            HttpRequest(
                method = "GET",
                path = "/api/v1/supervise/tasks/other-secret-conv",
                headers = mapOf("authorization" to "Bearer ${grant.rawToken}"),
                body = ByteArray(0),
                remote = InetAddress.getLoopbackAddress(),
            ),
        )
        assertEquals(403, otherRes.status)

        assertNull(
            AndroidSupervisionPort(
                runs = { emptyList() },
                remoteTask = { null },
                conversationExists = { false },
                latestTurn = { null },
            ).snapshot("missing"),
        )
    }
}
