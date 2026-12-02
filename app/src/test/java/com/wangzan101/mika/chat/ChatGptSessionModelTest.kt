package com.wangzan101.mika.chat

import com.wangzan101.mika.core.agent.Turn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChatGptSessionModelTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun activeOrLatestIdNeverAutoSpawnsWhenUserHasActiveSessionAndRespectsExplicitFresh() {
        val store = ConversationStore(tmp.newFolder())
        // 尚无会话时返回 null
        assertNull(store.activeOrLatestId(respectFresh = true))

        store.append("conv-1", Turn("帮我投递Boss", "已投递 2 个", "succeeded"))
        store.setTitle("conv-1", "Boss投递")
        // 没有设置 currentChat 时，自动复用最近一条顶层会话，不擅自新建
        assertEquals("conv-1", store.activeOrLatestId(respectFresh = true))

        // 即使 currentChat 意外指向隐藏子会话，也解析回所属顶层主会话
        store.append("child-1", Turn("子任务", "进行中", "succeeded"))
        store.setDeskParent("child-1", "conv-1")
        store.setCurrent(CurrentChat.Open("child-1"))
        assertEquals("conv-1", store.activeOrLatestId(respectFresh = true))

        // 用户显式点了「新建会话」(CurrentChat.Fresh)时，respectFresh=true 返回 null（允许新建），外部入口 respectFresh=false 仍回到最新会话
        store.setCurrent(CurrentChat.Fresh)
        assertNull(store.activeOrLatestId(respectFresh = true))
        assertEquals("conv-1", store.activeOrLatestId(respectFresh = false))
    }

    @Test fun appCrossSessionStoreSearchesAndReadsOtherTopLevelConversations() {
        val store = ConversationStore(tmp.newFolder())
        store.append("conv-boss", Turn("继续投递C++岗位", "已确认向瑞比浩科技投递成功", "succeeded"))
        store.setTitle("conv-boss", "Boss直聘投递")
        store.append("conv-boss-child", Turn("内部子任务", "隐藏进展", "succeeded"))
        store.setDeskParent("conv-boss-child", "conv-boss")

        store.append("conv-other", Turn("今天天气", "上海晴 22 度", "succeeded"))
        store.setTitle("conv-other", "天气查询")

        val cross = AppCrossSessionStore(store) { id ->
            if (id == "conv-boss") "运行中: 正在筛选第 5 个岗位" else null
        }

        // 在 conv-other 中列出其他会话：只包含顶层会话（排除隐藏子会话和当前会话自己）
        val recent = cross.recentSessions(excludeConversationId = "conv-other", limit = 5)
        assertEquals(listOf("conv-boss"), recent.map { it.conversationId })
        assertEquals("运行中: 正在筛选第 5 个岗位", recent.single().activeStatus)

        // 中文关键词跨会话检索（支持无空格中文短句）
        val hits = cross.search("刚才瑞比浩投递结果怎么样", excludeConversationId = "conv-other", limit = 5)
        assertEquals(1, hits.size)
        assertEquals("conv-boss", hits.single().conversationId)
        assertTrue(hits.single().matchedSnippet.contains("瑞比浩"))

        // 跨会话读取轮次（传入子会话 id 也自动归并到主会话）
        val turns = cross.readConversation("conv-boss-child", lastN = 5)
        assertEquals(1, turns.size)
        assertEquals("继续投递C++岗位", turns.single().userText)
    }
}
