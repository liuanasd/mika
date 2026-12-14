package com.wangzan101.mika.task

import com.wangzan101.mika.core.run.ChannelPeer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Only negative deduplication survives a restart, never a grant or message body. */
class FileFollowUpStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private val owner = Any()
    private val file get() = File(tmp.root, "followups.json")
    private fun queue() = FollowUpQueue(FileFollowUpQueueStore(file)) { owner }
    private fun item(id: String, thread: String = "thread-a") = QueuedFollowUp(id, thread, "private text $id", 1L)

    private fun phases(): List<String> {
        val seals = Json.parseToJsonElement(file.readText()).jsonArray.map { it.jsonObject }
        val keys = seals.map {
            assertEquals(setOf("message_digest_v2", "phase"), it.keys)
            it.getValue("message_digest_v2").jsonPrimitive.content
        }
        assertTrue(keys.all { it.matches(Regex("[0-9a-f]{64}")) })
        assertEquals(keys.size, keys.distinct().size)
        return seals.map { it.getValue("phase").jsonPrimitive.content }
    }

    @Test fun orderAndTextStayLiveButReloadRestoresOnlyReplaySeals() {
        val q = queue()
        val items = listOf(item("first"), item("second", "thread-b"), item("third"))
        items.forEach { assertTrue(q.add(it)) }
        assertEquals(items, q.changes.value)
        assertEquals(List(3) { "RESERVED" }, phases())
        val before = file.readBytes()
        val reopened = queue()
        assertTrue(reopened.changes.value.isEmpty())
        assertTrue(reopened.needsReview())
        items.forEach { assertFalse(reopened.add(it)) }
        assertArrayEquals(before, file.readBytes())
    }

    @Test fun channelPeerAndAuthorityCannotBeRecoveredFromDisk() {
        val q = queue()
        val item = item("channel-message").copy(
            channelPeer = ChannelPeer("wechat", "private-owner", "thread-a"), channelMessageId = "private-id",
        )
        assertTrue(q.add(item))
        assertTrue(q.matchesCurrent(item))
        assertFalse(q.matchesCurrent(item.copy(channelPeer = null)))
        assertNull(q.beginHandoff(item.copy(channelMessageId = "other-id")))
        assertEquals(listOf("RESERVED"), phases())
        assertFalse(file.readText().contains("private"))
        val reopened = queue()
        assertFalse(reopened.matchesCurrent(item))
        assertNull(reopened.beginHandoff(item))
        assertTrue(reopened.claimNext({ true }).isEmpty())
        assertFalse(reopened.add(item.copy(channelPeer = null)))
    }

    @Test fun claimedOrAmbiguousHandoffIsNotRequeuedAfterCrash() {
        val q = queue()
        val item = item("claim")
        assertTrue(q.add(item))
        assertEquals(item, q.claimNext({ true }).single())
        assertTrue(q.changes.value.single().claimed)
        assertTrue(queue().claimNext({ true }).isEmpty())
        assertSame(owner, q.beginHandoff(item))
        assertNull(q.beginHandoff(item))
        assertEquals(listOf("HANDOFF_UNKNOWN"), phases())
        val reopened = queue()
        assertTrue(reopened.needsReview())
        assertFalse(reopened.add(item))
        assertNull(reopened.beginHandoff(item))
    }

    @Test fun corruptFileIsPreservedInPlaceAndQueueStops() {
        file.writeText("not json")
        val before = file.readBytes()
        val q = queue()
        assertTrue(q.needsReview())
        assertTrue(q.changes.value.isEmpty())
        assertFalse(q.add(item("first")))
        assertTrue(q.claimNext({ true }).isEmpty())
        assertArrayEquals(before, file.readBytes())
        assertEquals(listOf(file), tmp.root.listFiles()!!.toList())
    }

    @Test fun dropConversationRetiresOnlyItsSealsAndAckCannotReplay() {
        val q = queue()
        val a = item("first")
        val b = item("second", "thread-b")
        assertTrue(q.add(a))
        assertTrue(q.add(b))
        q.dropConversation("thread-a")
        assertEquals(listOf(b), q.changes.value)
        assertEquals(listOf("RETIRED", "RESERVED"), phases())
        assertFalse(q.add(a))
        assertSame(owner, q.beginHandoff(b))
        q.relayAccepted(b.id)
        assertEquals(listOf("RETIRED", "RELAY_ACCEPTED"), phases())
        val reopened = queue()
        assertFalse(reopened.needsReview())
        assertFalse(reopened.add(a))
        assertFalse(reopened.add(b))
        assertTrue(reopened.add(item("new-request")))
    }
}
