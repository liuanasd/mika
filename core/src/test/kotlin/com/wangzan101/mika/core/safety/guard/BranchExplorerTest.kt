package com.wangzan101.mika.core.safety.guard

import com.wangzan101.mika.core.screen.StateDiff
import org.junit.Assert.*
import org.junit.Test

class BranchExplorerTest {
    @Test fun twoHopCyclePrunesBranchAndNeverDispatchesNextAction() {
        val b = BranchExplorer(10)
        assertNull(b.step(1, 2))
        assertEquals(BranchStop.Cycle, b.step(2, 1))
        assertFalse(b.reserve())
        assertEquals(1L, b.branch?.checkpoint)
        assertFalse(b.reserveBack(1, reversible = true))
        b.startAlternative()
        assertNull(b.step(1, 3))
        assertEquals(7, b.remainingSteps)
    }

    @Test fun threeUnchangedSettledActionsTripAndUnknownBreaksSequence() {
        val b = BranchExplorer(10)
        repeat(2) { assertNull(b.step(1, 1)) }
        assertTrue(b.reserve())
        assertNull(b.complete(null))
        repeat(2) { assertNull(b.step(1, 1)) }
        assertEquals(BranchStop.NoChange, b.step(1, 1))
        assertFalse(b.reserve())
    }

    @Test fun structuralChangeWithSameSignatureDoesNotTripNoChange() {
        val b = BranchExplorer(10)
        repeat(5) {
            assertTrue(b.reserve())
            assertNull(b.complete(StateDiff(1L, 1L, stateChanged = true)))
        }
    }

    @Test fun sharedGlobalBudgetSurvivesAlternativesAndCountsRollback() {
        val b = BranchExplorer(3)
        b.step(1, 2)
        assertTrue(b.reserveBack(2, reversible = true))
        assertTrue(b.finishBack(diff(2, 1)))
        assertNull(b.step(1, 3))
        assertFalse(b.reserve())
        assertEquals(BranchStop.GlobalBudget, b.stop)
        b.startAlternative()
        assertFalse(b.reserve())
    }

    @Test fun rollbackStopsAfterThreeRegardlessOfBranchBudget() {
        val b = BranchExplorer(20)
        for (i in 1L..4L) b.step(i, i + 1)
        for (i in 5L downTo 3L) {
            assertTrue(b.reserveBack(i, reversible = true))
            assertFalse(b.finishBack(diff(i, i - 1)))
        }
        assertEquals(BranchStop.CheckpointLost, b.stop)
        assertFalse(b.reserveBack(2, reversible = true))
        assertEquals(13, b.remainingSteps)
    }

    @Test fun backBudgetIsSharedAcrossAlternatives() {
        val b = BranchExplorer(30)
        for (i in 2L..4L) {
            b.step(1, i)
            assertTrue(b.reserveBack(i, reversible = true))
            assertTrue(b.finishBack(diff(i, 1)))
        }
        b.step(1, 5)
        assertFalse(b.reserveBack(5, reversible = true))
        assertEquals(BranchStop.CheckpointLost, b.stop)
        assertEquals(23, b.remainingSteps)
    }

    @Test fun unknownTransitionPreventsAutomaticBackEvenIfPageDiffExists() {
        val b = BranchExplorer(8)
        assertTrue(b.reserve())
        assertNull(b.complete(diff(1, 2), reversible = false))
        assertNull(b.step(2, 3))
        assertFalse(b.reserveBack(3, reversible = true))
        assertEquals(BranchStop.CheckpointLost, b.stop)
    }

    @Test fun unknownOrWrongRollbackResultDoesNotRetry() {
        val b = BranchExplorer(8)
        b.step(1, 2)
        assertTrue(b.reserveBack(2, reversible = true))
        assertFalse(b.finishBack(diff(2, 9)))
        assertFalse(b.reserveBack(2, reversible = true))
        assertEquals(BranchStop.CheckpointLost, b.stop)
    }

    @Test fun refusesUnprovedRollbackWithoutSpendingBudget() {
        val b = BranchExplorer(8)
        b.step(1, 2)
        assertFalse(b.reserveBack(2, reversible = false))
        assertFalse(b.reserveBack(2, reversible = true))
        assertEquals(7, b.remainingSteps)
    }

    @Test fun branchBudgetStopsBeforeSeventhAction() {
        val b = BranchExplorer(20)
        for (i in 1L..6L) assertNull(b.step(i, i + 1))
        assertFalse(b.reserve())
        assertEquals(BranchStop.BranchBudget, b.stop)
        b.startAlternative()
        assertTrue(b.reserve())
    }

    @Test fun discontinuityDoesNotCreateFalseCycle() {
        val b = BranchExplorer(10)
        assertNull(b.step(1, 2))
        assertNull(b.step(3, 1))
        assertEquals(3L, b.branch?.checkpoint)
    }

    private fun BranchExplorer.step(a: Long, b: Long): BranchStop? {
        assertTrue(reserve())
        return complete(diff(a, b))
    }

    private fun diff(a: Long, b: Long) = StateDiff(a, b, stateChanged = a != b)
}
