package com.wangzan101.mika.wechat

import com.wangzan101.mika.core.cap.wechat.WechatAccount
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.settings.KeyCipher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WechatSessionSelectionTest {
    @get:Rule val tmp = TemporaryFolder()

    private val cipher = object : KeyCipher {
        override fun encrypt(plain: ByteArray) = plain
        override fun decrypt(data: ByteArray) = data
    }

    @Test fun setThreadSwitchesActiveConversationAndKeepsPreviousThreadDeliverable() {
        val dir = tmp.newFolder()
        val store = WechatStore(dir, cipher)
        val account = WechatAccount("tok", "https://example.invalid/", "bot", "owner-1")
        store.saveAccount(account)
        store.setEnabled(true)

        val defaultPeer = store.messagePeer(account, "ctx-1")!!
        assertEquals(defaultPeer.threadId, store.activeThreadId.value)

        // 切换到指定 UI 会话（例如 Boss 直聘会话）
        assertTrue(store.setThread("boss-conv-123"))
        assertEquals("boss-conv-123", store.currentThreadId())
        assertEquals("boss-conv-123", store.activeThreadId.value)

        val nextPeer = store.messagePeer(account, "ctx-2")!!
        assertEquals("boss-conv-123", nextPeer.threadId)
        assertTrue(store.accepts(nextPeer, account))
        // 旧会话仍在途的结果通知仍可回传到微信，不静默丢弃
        assertTrue(store.accepts(defaultPeer, account))

        // 重启后持久化保留
        val reloaded = WechatStore(dir, cipher)
        assertEquals("boss-conv-123", reloaded.currentThreadId())
        assertEquals("boss-conv-123", reloaded.activeThreadId.value)
        assertTrue(reloaded.accepts(defaultPeer, account))
    }

    @Test fun createNewThreadGeneratesDistinctConversationAndRebindClearsHistory() {
        val store = WechatStore(tmp.newFolder(), cipher)
        val account1 = WechatAccount("tok1", "https://example.invalid/", "bot1", "owner-1")
        store.saveAccount(account1)
        store.setEnabled(true)

        val first = store.createNewThread()
        val second = store.createNewThread()
        assertNotNull(first)
        assertNotNull(second)
        assertNotEquals(first, second)
        assertEquals(second, store.activeThreadId.value)

        // 换绑新账号后彻底清空旧账号的线程权限
        val account2 = WechatAccount("tok2", "https://example.invalid/", "bot2", "owner-2")
        store.saveAccount(account2)
        store.setEnabled(true)
        assertFalse(store.accepts(ChannelPeer(WechatChannel.ID, "owner-1", first!!), account2))
        assertFalse(store.accepts(ChannelPeer(WechatChannel.ID, "owner-1", second!!), account2))
    }
}
