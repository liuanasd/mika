package com.wangzan101.mika.chat

import com.wangzan101.mika.chat.ui.ChatUi
import com.wangzan101.mika.chat.ui.rebuildForConversation
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.core.frontdesk.DeskReport
import com.wangzan101.mika.core.frontdesk.DeskSink
import com.wangzan101.mika.core.frontdesk.DeskTaskPort
import com.wangzan101.mika.core.frontdesk.DispatchOutcome
import com.wangzan101.mika.core.run.ExecutionMode
import com.wangzan101.mika.frontdesk.DeskRegistry
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionIsolationTest {
    @get:Rule val tmp = TemporaryFolder()

    private class NoOpPort : DeskTaskPort {
        override fun dispatch(words: String, note: String, parentConversation: String): DispatchOutcome =
            DispatchOutcome.Started("t1")

        override fun state(taskId: String): StateFlow<TaskState>? = null
        override fun queuePosition(taskId: String): Int? = null
        override fun steer(taskId: String, words: String) = false
        override fun answer(taskId: String, words: String) = false
        override fun cancel(taskId: String) = false
    }

    private object NoSink : DeskSink {
        override suspend fun record(conversationId: String, report: DeskReport) {}
    }

    @Test
    fun standaloneConversationsDoNotLeakTurnsOrCrossSessionRawHistory() = runBlocking {
        val convStore = ConversationStore(tmp.newFolder("convs"))
        convStore.append("conv-a", Turn("我的临时订单号是 A-9981", "已收到", "succeeded"))
        convStore.append("conv-b", Turn("帮我查一下天气", "今天晴", "succeeded"))

        assertEquals(1, convStore.turns("conv-a").size)
        assertEquals(1, convStore.turns("conv-b").size)
        assertFalse(convStore.turns("conv-b").any { it.userText.contains("A-9981") })

        // App-side DeskRegistry enforces crossSession = null so conv-b never pulls conv-a raw chat history
        val registry = DeskRegistry(convStore, NoOpPort(), NoSink, memory = { null }, crossSession = null)
        val renderedBg = registry.background("conv-b").render("帮我查一下明天上海天气")
        assertNull(renderedBg?.takeIf { it.contains("A-9981") })
    }

    @Test
    fun switchingConversationResetsExecutionModeToIsolatedDefault() {
        val before = ChatUi(
            conversationId = "conv-1",
            executionMode = ExecutionMode.MainScreen,
            explicitExecutionMode = true,
        )
        val after = before.rebuildForConversation("conv-2")
        assertEquals("conv-2", after.conversationId)
        assertEquals(ExecutionMode.VirtualDisplay, after.executionMode)
        assertFalse(after.explicitExecutionMode)
        assertTrue(after.exchanges.isEmpty())
    }
}
