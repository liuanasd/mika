package com.wangzan101.mika.core.cloud

import org.junit.Test
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

class CloudIntentLandingTest {
    private val pkg = "test.settings"
    private val previous = CloudIntentWindow(pkg, 7, 100)

    @Test fun foregroundPackageAloneNeverConfirmsLink() {
        val landing = CloudIntentLanding(pkg, previous)
        repeat(3) { assertFalse(landing.confirmed(previous, null)) }
        repeat(2) { assertFalse(landing.confirmed(previous.copy(structure = 200), null)) }
        repeat(2) { assertFalse(landing.confirmed(previous.copy(id = 8), null)) }
    }

    @Test fun aMatchingActivityEventMustBelongToTheForegroundWindow() {
        val landing = CloudIntentLanding(pkg, previous)
        assertFalse(landing.confirmed(previous, 8))
        assertFalse(landing.confirmed(previous.copy(packageName = "other.app"), 7))
        assertTrue(landing.confirmed(previous, 7))
    }

    @Test fun aNewWindowMustSettleAndHaveDifferentStructure() {
        val landing = CloudIntentLanding(pkg, previous)
        val next = CloudIntentWindow(pkg, 8, 200)
        assertFalse(landing.confirmed(next, null))
        assertTrue(landing.confirmed(next, null))
    }

    @Test fun missingBaselineDoesNotTurnPackagePresenceIntoProof() {
        val landing = CloudIntentLanding(pkg, null)
        repeat(2) { assertFalse(landing.confirmed(previous, null)) }
        assertTrue(landing.confirmed(previous, 7))
    }
}
