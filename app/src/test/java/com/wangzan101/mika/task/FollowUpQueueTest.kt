package com.wangzan101.mika.task

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowUpQueueTest {
    private val owner = Any()
    private fun item(id: String, conversation: String = "c", text: String = id, source: QueuedSource = QueuedSource.Explicit) =
        QueuedFollowUp(id, conversation, text, 0L, source)

    @Test fun fifoPerConversationAndOneAtATime() {
        val q = FollowUpQueue { owner }
        q.add(item("a1"))
        q.add(item("a2"))
        q.add(item("b1", "b"))
        // Each dispatch claims exactly one item, even with several free conversations.
        assertEquals(listOf("a1"), q.claimNext({ true }).map { it.id })
        assertEquals(listOf("b1"), q.claimNext({ true }, "b").map { it.id })
        // 取走的第一条还留在 changes 里(claimed),不会再被取;第二条继续排着
        assertEquals(listOf("a2"), q.claimNext({ true }, "c").map { it.id })
        assertEquals(emptyList<QueuedFollowUp>(), q.claimNext({ true }, "c"))
        assertEquals(listOf("a1", "a2", "b1"), q.changes.value.map { it.id })
        assertTrue(q.changes.value.all { it.claimed })
        q.remove("a1")
        assertEquals(listOf("a2", "b1"), q.changes.value.map { it.id })
    }

    @Test fun onlyFreeConversationsAreClaimed() {
        val q = FollowUpQueue { owner }
        q.add(item("a1", "a"))
        q.add(item("b1", "b"))
        assertEquals(listOf("b1"), q.claimNext({ it == "b" }).map { it.id })
        assertEquals(emptyList<QueuedFollowUp>(), q.claimNext({ it == "b" }))
        assertTrue(q.contains("a"))
    }

    @Test fun claimedCannotBeCancelledButUnclaimedCan() {
        val q = FollowUpQueue { owner }
        q.add(item("a1"))
        assertEquals(listOf("a1"), q.claimNext({ true }).map { it.id })
        assertNull(q.cancel("a1"))
        assertTrue(q.remove("a1"))
        q.add(item("a2"))
        assertEquals("a2", q.cancel("a2")?.id)
        assertFalse(q.contains("c"))
    }

    @Test fun idempotentAddDoesNotUnclaimOrReplaceReservedText() {
        val q = FollowUpQueue { owner }
        val original = item("a1", text = "旧")
        assertTrue(q.add(original))
        assertEquals(original, q.claimNext({ true }).single())
        assertTrue(q.add(original))
        assertFalse(q.add(item("a1", text = "新")))
        assertEquals(original.copy(claimed = true), q.changes.value.single())
        assertTrue(q.claimNext({ true }).isEmpty())
        assertTrue(q.beginHandoff(original) === owner)
        assertNull(q.beginHandoff(original))
    }

    @Test fun dropConversationRemovesOnlyThatConversation() {
        val q = FollowUpQueue { owner }
        q.add(item("a1", "a"))
        q.add(item("b1", "b"))
        q.dropConversation("a")
        assertEquals(listOf("b"), q.changes.value.map { it.conversationId })
        assertFalse(q.contains("a"))
        assertTrue(q.contains("b"))
    }

    @Test fun failedSaveIsNotReportedAsDurableQueue() {
        val failing = object : FollowUpQueueStore {
            override fun load(): List<QueuedFollowUp> = emptyList()
            override fun save(items: List<QueuedFollowUp>) = error("disk full")
        }
        val q = FollowUpQueue(failing) { owner }
        assertFalse(q.add(item("a1")))
        assertTrue(q.needsReview())
        assertEquals(emptyList<QueuedFollowUp>(), q.changes.value)
        assertFalse(q.contains("c"))
        assertEquals(emptyList<QueuedFollowUp>(), q.claimNext({ true }))
    }

    @Test fun failedCancellationSaveKeepsTheItemVisibleAndPending() {
        val store = MemoryFollowUpQueueStore()
        val failing = object : FollowUpQueueStore by store {
            override fun save(items: List<QueuedFollowUp>) {
                if (items.isEmpty()) error("read only")
                store.save(items)
            }
        }
        val q = FollowUpQueue(failing) { owner }
        assertTrue(q.add(item("a1")))
        assertNull(q.cancel("a1"))
        assertEquals(listOf(item("a1")), q.pendingFor("c"))
        assertEquals(q.pendingFor("c"), store.load())
        assertTrue(q.needsReview())
        assertNull(q.beginHandoff(item("a1")))
        val reopened = FollowUpQueue(failing) { owner }
        assertTrue(reopened.needsReview())
        assertTrue(reopened.claimNext({ true }).isEmpty())
    }

    @Test fun clearDropsEverythingIncludingClaimedSoNothingRunsAfterResume() {
        val q = FollowUpQueue { owner }
        q.add(item("a1"))
        q.add(item("a2"))
        q.add(item("b1", "b"))
        q.claimNext({ true })
        assertEquals(listOf("a1", "a2", "b1"), q.clear().map { it.id })
        assertTrue(q.changes.value.isEmpty())
        assertEquals(emptyList<QueuedFollowUp>(), q.claimNext({ true }))
        assertEquals(emptyList<QueuedFollowUp>(), q.clear())
    }

    @Test fun credentialReplacementAndDelayedIntentDoNotAuthorizeAHandoff() {
        var current: Any? = null
        val queue = FollowUpQueue { current }
        val original = item("message-a")
        assertFalse(queue.add(original))
        current = owner
        assertTrue(queue.add(original))
        assertNull(queue.beginHandoff(original.copy(text = "changed")))
        current = Any()
        assertFalse(queue.matchesCurrent(original))
        assertFalse(queue.add(original))
        assertTrue(queue.claimNext({ true }).isEmpty())
        assertNull(queue.beginHandoff(original))
        assertTrue(queue.interrupt())
        assertTrue(queue.needsReview())
        assertTrue(queue.changes.value.isEmpty())
    }
}
