package com.wangzan101.mika.cloud

import com.wangzan101.mika.settings.FeatureFlagsCapsuleTest.MemoryPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Reconstruct from a preference snapshot, not an Android process-kill claim. */
class PlanJournalRecoveryTest {
    @Test fun sameEffectInANewTaskCannotPassTheNativeReservationAfterReconstruction() {
        val original = MemoryPrefs()
        val key = planHash("test-effect".toByteArray())
        var calls = 0
        fun handOff(journal: PlanJournal, id: String) {
            journal.reserve("local-scope", id, key)
            calls++
        }
        handOff(PlanJournal(original), "first")
        val reopened = MemoryPrefs()
        original.all.forEach { (name, value) -> check(reopened.edit().putString(name, value as String).commit()) }
        val journal = PlanJournal(reopened)
        assertTrue(journal.unresolved("local-scope", "first"))
        journal.settle("local-scope", "unrelated")
        for (id in listOf("first", "new-task")) {
            val halt = assertThrows(PlanHalt::class.java) { handOff(journal, id) }
            assertEquals("DUPLICATE_EFFECT", halt.reason)
        }
        assertEquals(1, calls)
        assertFalse(journal.unresolved("other-scope", "first"))
        journal.settle("local-scope", "first")
        assertFalse(journal.unresolved("local-scope", "first"))
    }
}
