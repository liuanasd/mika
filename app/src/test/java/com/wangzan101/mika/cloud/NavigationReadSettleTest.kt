package com.wangzan101.mika.cloud

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class NavigationReadSettleTest {
    private val drift = PlanHalt("SCREEN_CHANGED", "changed")
    private fun raced(): Nothing = throw NavigationReadRace(drift)

    @Test fun stableFirstReadDoesNotWait() = runBlocking {
        var reads = 0
        val out = settleNavigationRead(11, { 10L }, { fail("no wait") }) {
            assertFalse(it); reads++; "coherent"
        }
        assertEquals("coherent", out); assertEquals(1, reads)
    }

    @Test fun secondCoherentReadCanBindExactlyOnce() = runBlocking {
        val flags = mutableListOf<Boolean>()
        var clock = 0L
        // Handoff lives after this function and cannot be run by a retry.
        var handoffs = 0
        val out = settleNavigationRead(500, { clock }, { clock += it }) { recheck ->
            flags.add(recheck)
            if (flags.size == 1) raced()
            "one-fresh-binding"
        }
        if (out == "one-fresh-binding") handoffs++
        assertEquals(listOf(false, true), flags); assertEquals(80L, clock); assertEquals(1, handoffs)
    }

    @Test fun churningWindowHasTwoExtraReadsAtMost() = runBlocking {
        val flags = mutableListOf<Boolean>(); var t = 0L
        val failure = runCatching {
            settleNavigationRead<Nothing>(800L, { t }, { t += it }) { flags += it; raced() }
        }.exceptionOrNull()
        assertSame(drift, failure); assertEquals(listOf(false, true, true), flags); assertEquals(160L,t)
    }

    @Test fun genericScreenChangeScopeOrOtherGuardsAreNeverRetried() = runBlocking {
        for (code in listOf("SCREEN_CHANGED", "STALE_FRAME","WINDOW_TRANSITION", "APP_CHANGED", "PROTECTED_SCREEN","SESSION_CHANGED")) {
            val other = PlanHalt(code,"")
            var reads=0
            val error = runCatching {
                settleNavigationRead<Nothing>(1000L, { 1L }, { fail("no wait") }) { reads++; throw other }
            }.exceptionOrNull()
            assertSame(other,error); assertEquals(1,reads)
        }
    }

    @Test fun signedDeadlineAndCancellationStillFenceReads() = runBlocking {
        var reads=0
        assertSame(drift, runCatching {
            settleNavigationRead<Nothing>(81L, { 1L }, { fail("no budget") }) { reads++; raced() }
        }.exceptionOrNull())
        assertEquals(1,reads)
        var t=0L
        val expired = runCatching {
            settleNavigationRead<Nothing>(90L, { t }, { t=100L }) { reads++; raced() }
        }.exceptionOrNull()
        assertEquals("EXPIRED_FRAME",(expired as PlanHalt).reason); assertEquals(2,reads)
        val stop = CancellationException("stopped")
        assertSame(stop,runCatching {
            settleNavigationRead<Nothing>(900L, { 1L }, { throw stop }) { reads++; raced() }
        }.exceptionOrNull())
        assertEquals(3,reads)
    }
}
