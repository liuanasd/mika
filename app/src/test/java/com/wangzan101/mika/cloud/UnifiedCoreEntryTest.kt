package com.wangzan101.mika.cloud

import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedCoreEntryTest {
    @Test
    fun devAndReleaseShareUnifiedPlannerCore() {
        assertTrue(isUnifiedAgentCoreEnabled("com.wangzan101.mika"))
        assertTrue(isUnifiedAgentCoreEnabled("com.wangzan101.mika.dev"))
    }

    @Test
    fun legacyInviteAndQuotaGatesAreRemoved() {
        val mode = InputMode.Auto
        assertTrue(mode.permitsDevice)
    }
}