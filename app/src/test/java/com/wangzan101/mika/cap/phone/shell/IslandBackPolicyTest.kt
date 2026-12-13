package com.wangzan101.mika.cap.phone.shell

import org.junit.Assert.*
import org.junit.Test

class IslandBackPolicyTest {
    private val target = IslandBackPolicy.Binding(7, 42, "org.example.fixture", 10200)

    @Test fun oneTargetedPairOnlyOnExactLiveBinding() {
        val calls = mutableListOf<Int>()
        assertTrue(IslandBackPolicy.deliver(target, { target }) { calls.add(it) })
        assertEquals(listOf(target.uid), calls)
    }

    @Test fun neverAdmitMainOrMissingIdentity() {
        for (bad in listOf(target.copy(display = 0), target.copy(display = -1), target.copy(task = 0),
            target.copy(pkg = ""), target.copy(uid = -1), target.copy(uid = 0))) {
            assertFalse(IslandBackPolicy.deliver(bad, { bad }) { throw AssertionError("no input permitted") })
        }
    }

    @Test fun noKeyOnChangedOwnerOrUncertainRead() {
        var calls = 0
        for (other in listOf(null, target.copy(display = 0), target.copy(display = 8),
            target.copy(task = 43), target.copy(pkg = "other.app"), target.copy(uid = 10201))) {
            assertFalse(IslandBackPolicy.deliver(target, { other }) { calls++; true })
        }
        assertFalse(IslandBackPolicy.deliver(target, { throw SecurityException() }) { calls++; true })
        assertEquals(0, calls)
    }

    @Test fun rejectionOrExceptionDoesNotRetryOrFallBack() {
        var calls = 0
        assertFalse(IslandBackPolicy.deliver(target, { target }) { calls++; false })
        assertEquals(1, calls)
        assertFalse(IslandBackPolicy.deliver(target, { target }) { calls++; throw IllegalStateException() })
        assertEquals(2, calls)
    }
}
