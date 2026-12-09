package com.wangzan101.mika.core.learn.memory

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

class EpochMemoryTest {
    @Test fun startupBudgetAccountsForUtf8AndSeparators() {
        val parts = listOf("你好".repeat(130), "ignored".repeat(999), "x")
        val prefix = requireNotNull(StartupMemoryPrefix.freeze(parts))
        assertTrue(prefix.toByteArray(Charsets.UTF_8).size <= StartupMemoryPrefix.MAX_TOKENS)
        assertEquals(parts[0] + "\n\nx", prefix)
    }

    @Test fun clipsUtf8WithoutSplittingAnEmoji() {
        assertEquals("A", StartupMemoryPrefix.clip("A🌍字", 4))
        assertEquals("A🌍", StartupMemoryPrefix.clip("A🌍字", 5))
        assertEquals("A🌍字", StartupMemoryPrefix.clip("A🌍字", 8))
    }

    @Test fun oversizedAndBlankMemoryNeverLeaksIntoPrefix() {
        assertNull(StartupMemoryPrefix.freeze(listOf(" ", "🌍".repeat(201))))
    }

    @Test fun twoEpochsCanFoldWithoutMutatingStablePrefixOrLiveTail() {
        val epochs = EpochMemory<Int>("stable", 15) { prior, steps -> listOfNotNull(prior, "${steps.first()}:${steps.last()}").joinToString(",") }
        (1..32).forEach(epochs::record)
        assertEquals(EpochMemory.View("stable", 2, "1:15,16:30", listOf(31, 32)), epochs.view())
    }

    @Test fun failedCompressorKeepsEpochAndCanRetry() {
        var succeeds = false
        val epochs = EpochMemory<Int>(null, 18) { _, _ -> if (succeeds) "verified summary" else "" }
        (1..17).forEach(epochs::record)
        assertThrows(IllegalStateException::class.java) { epochs.record(18) }
        assertEquals((1..18).toList(), epochs.view().recentSteps)
        assertThrows(IllegalStateException::class.java) { epochs.record(19) }
        succeeds = true
        epochs.compact()
        assertEquals(EpochMemory.View<Int>(null, 1, "verified summary", emptyList()), epochs.view())
    }

    @Test fun summaryMustRemainBoundedAndCadenceMustBeInRange() {
        assertThrows(IllegalArgumentException::class.java) { EpochMemory<Int>("prefix", 21) { _, _ -> "summary" } }
        val epochs = EpochMemory<Int>("prefix", 15) { _, _ -> "x".repeat(EpochMemory.MAX_SUMMARY_BYTES + 1) }
        (1..14).forEach(epochs::record)
        assertThrows(IllegalStateException::class.java) { epochs.record(15) }
        assertEquals(15, epochs.view().recentSteps.size)
    }

    @Test fun ledgerAllowsOnlyTheExpectedTransitions() {
        val allowed = setOf(
            ActionLedgerState.PREPARED to ActionLedgerState.IN_FLIGHT,
            ActionLedgerState.IN_FLIGHT to ActionLedgerState.CONFIRMED,
            ActionLedgerState.IN_FLIGHT to ActionLedgerState.UNKNOWN,
        )
        ActionLedgerState.entries.forEach { from ->
            ActionLedgerState.entries.forEach { to ->
                assertEquals((from to to) in allowed, from.mayAdvanceTo(to))
            }
        }
        assertFalse(ActionLedgerState.UNKNOWN.mayAdvanceTo(ActionLedgerState.IN_FLIGHT))
    }
}
