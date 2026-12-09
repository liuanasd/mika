package com.wangzan101.mika.core.learn.memory

import com.wangzan101.mika.core.agent.RunOutcome
import com.wangzan101.mika.core.agent.TaskState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupPreferenceProjectionTest {
    private fun pref(
        id: String, scope: String? = "current", type: String = "user_said",
        kind: MemoryKind = MemoryKind.preference, status: MemoryStatus = MemoryStatus.active,
        content: String = "Prefer $id", pinned: Boolean = false,
    ) = MemoryItem(id, kind, content, emptyList(), MemorySource(type, conversationId = scope, atMs = 1),
        status, pinned = pinned, createdAt = 1, updatedAt = 1)

    @Test fun onlyAuthorizedLocalPreferencesAreProjected() {
        val items = listOf(
            pref("current"), pref("pinned-global", null, "manual", pinned = true),
            pref("other-private", "other"), pref("other-manual", "other", "manual"),
            pref("inferred", type = "inferred"), pref("pending", status = MemoryStatus.pending),
            pref("fact", kind = MemoryKind.fact), pref("sensitive", content = "验证码: 123456"),
        )
        assertEquals(listOf("pinned-global", "current"), StartupPreferenceProjection.select(items, "current").map { it.id })
    }

    @Test fun removalAndRankingAreDeterministicAndBounded() {
        val items = (0..30).map { pref(it.toString().padStart(2, '0')) }
        val updated = items.drop(1)
        assertEquals((1..16).map { it.toString().padStart(2, '0') },
            StartupPreferenceProjection.select(updated.reversed(), "current").map { it.id })
    }

    @Test fun onlyReviewedVerifiedDoneCanLearnSelectors() {
        val verified = TaskState.Succeeded("done", verified = true, reviewed = true)
        assertTrue(VerifiedTaskEvidence.mayLearn(verified, RunOutcome.Done))
        assertFalse(VerifiedTaskEvidence.mayLearn(verified.copy(reviewed = false), RunOutcome.Done))
        assertFalse(VerifiedTaskEvidence.mayLearn(verified.copy(verified = false), RunOutcome.Done))
        assertFalse(VerifiedTaskEvidence.mayLearn(verified.copy(unconfirmed = listOf("target")), RunOutcome.Done))
        assertFalse(VerifiedTaskEvidence.mayLearn(verified, RunOutcome.Partial))
        assertFalse(VerifiedTaskEvidence.mayLearn(verified, null))
        assertFalse(VerifiedTaskEvidence.mayLearn(TaskState.Cancelled, RunOutcome.Done))
    }
}
