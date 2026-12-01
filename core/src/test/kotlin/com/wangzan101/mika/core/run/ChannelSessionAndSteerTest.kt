package com.wangzan101.mika.core.run

import com.wangzan101.mika.core.action.ConfirmChoice
import com.wangzan101.mika.core.agent.AgentLoop
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.testing.answerReply
import com.wangzan101.mika.core.tool.FakeScreen
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelSessionAndSteerTest {
    @Test fun parsesSessionCommandsAndIgnoresNormalMessages() {
        assertTrue(ChannelCommands.isListSessions("/会话"))
        assertTrue(ChannelCommands.isListSessions("会话列表"))
        assertTrue(ChannelCommands.isListSessions("/sessions"))
        assertTrue(ChannelCommands.isNewSession("/新会话"))
        assertTrue(ChannelCommands.isNewSession("/new"))
        assertEquals("1", ChannelCommands.switchTarget("/切换 1"))
        assertEquals("Boss直聘", ChannelCommands.switchTarget("/切换   Boss直聘"))
        assertEquals("2", ChannelCommands.switchTarget("/switch 2"))
        assertEquals("3", ChannelCommands.switchTarget("/会话 3"))
        assertNull(ChannelCommands.switchTarget("/切换"))
        assertFalse(ChannelCommands.isSessionCommand("帮我切换一下账号"))
        assertFalse(ChannelCommands.isSessionCommand("继续boss的任务"))
    }

    @Test fun gatewayRoutesSessionCommandsWithoutStartingNewTask() = runTest {
        val peer = ChannelPeer("wechat", "owner", "thread-1")
        val handledCommands = mutableListOf<String>()
        val startedTasks = mutableListOf<String>()
        val acked = mutableListOf<String>()
        var sink: ChannelInputSink? = null
        val channel = object : Channel {
            override val id = "wechat"
            override val confirms = false
            override fun isAlive(peer: ChannelPeer) = true
            override fun start(sinkInput: ChannelInputSink): AutoCloseable {
                sink = sinkInput
                return AutoCloseable { sink = null }
            }
            override fun acknowledge(messageId: String) { acked += messageId }
            override suspend fun send(peer: ChannelPeer, delivery: Delivery) = SendOutcome.Delivered
        }
        val gateway = ChannelGateway(
            owners = MemoryOwnerIdentity().also { it.bind(peer) },
            activeAsk = { null },
            route = object : ChannelGateway.Route {
                override suspend fun newTask(peer: ChannelPeer, messageId: String, text: String) { startedTasks += text }
                override suspend fun paused(peer: ChannelPeer, messageId: String) = Unit
                override suspend fun answer(threadId: String, askId: String, text: String) = false
                override suspend fun confirm(threadId: String, askId: String, choice: ConfirmChoice) = false
                override suspend fun stop(runId: RunId) = Unit
                override suspend fun cancelAsk(threadId: String) = Unit
                override suspend fun sessionCommand(peer: ChannelPeer, messageId: String, text: String): Boolean {
                    handledCommands += text
                    return true
                }
            },
        )
        gateway.start(channel).use {
            sink!!.receive(ChannelInput.Text(peer, "m1", "/会话"))
            sink!!.receive(ChannelInput.Text(peer, "m2", "/切换 1"))
            sink!!.receive(ChannelInput.Text(peer, "m3", "/新会话"))
            sink!!.receive(ChannelInput.Text(peer, "m4", "继续投递C++"))
        }
        assertEquals(listOf("/会话", "/切换 1", "/新会话"), handledCommands)
        assertEquals(listOf("m1", "m2", "m3"), acked)
        assertEquals(listOf("继续投递C++"), startedTasks)
    }

    @Test fun multipleSteersAppendLatestMessagePriorityNotice() = runTest {
        val inbox = RunInbox()
        val entered = CompletableDeferred<Unit>()
        val requests = mutableListOf<List<Message>>()
        val model = object : ChatModel {
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 128_000, reasoning = false)
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                requests += messages.toList()
                return if (requests.size == 1) {
                    entered.complete(Unit)
                    awaitCancellation()
                } else {
                    answerReply("按最新指令处理")
                }
            }
        }
        val running = async {
            AgentLoop(model, toolDispatcher(FakeScreen()), "BASE").run(RunSpec(RunId("r1"), "旧任务", "t1"), inbox)
        }
        entered.await()
        assertEquals(InputReceipt.Accepted, inbox.steer("s1", "第一条更正"))
        assertEquals(InputReceipt.Accepted, inbox.steer("s2", "以这条最新消息为准"))
        val end = running.await()
        assertTrue(end is TaskState.Succeeded)
        val lastReqText = requests.last().flatMap { it.parts.filterIsInstance<Part.Text>() }.joinToString("\n") { it.text }
        assertTrue(lastReqText.contains("第一条更正"))
        assertTrue(lastReqText.contains("以这条最新消息为准"))
        assertTrue(lastReqText.contains("Treat the LAST user message as the latest authoritative instruction"))
    }
}
