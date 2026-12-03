package com.wangzan101.mika.cap.phone

import com.wangzan101.mika.cap.phone.a11y.EventDrivenSettler
import com.wangzan101.mika.cap.phone.display.FrameMath
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.FeatureFlagsCapsuleTest
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DoubaoUpgradeAppTest {

    @Test
    fun eventDrivenSettlerReturnsPromptlyOnceWindowEventsStop() = runBlocking {
        val events = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
        val emitter = launch {
            delay(30L)
            events.tryEmit(Unit)
            delay(40L)
            events.tryEmit(Unit)
        }
        val res = EventDrivenSettler.awaitSettled(
            events = events,
            now = System::currentTimeMillis,
            sleep = { delay(it) },
            quietMs = 150L,
            minWaitMs = 50L,
            capMs = 1_500L,
        )
        emitter.cancel()
        assertTrue("Expected settled=true after events quieted", res.settled)
        assertTrue("Expected at least 1 event seen", res.eventsSeen >= 1)
        assertTrue("Expected prompt return far below 1500ms cap (was ${res.waitedMs}ms)", res.waitedMs < 900L)
    }

    @Test
    fun eventDrivenSettlerRespectsCapWhenIdle() = runBlocking {
        val res = EventDrivenSettler.awaitSettled(
            events = emptyFlow(),
            now = System::currentTimeMillis,
            sleep = { delay(it) },
            quietMs = 100L,
            minWaitMs = 50L,
            capMs = 500L,
        )
        assertTrue(res.settled)
        assertTrue(res.waitedMs < 400L)
    }

    @Test
    fun frameMathProportionallyDownscalesHighDpiDisplays() {
        // iQOO 11S 1440x3200 -> longEdge capped at 1280 => 576x1280
        val (w1, h1) = FrameMath.computeScaledSize(1440, 3200, maxShortEdge = 720, maxLongEdge = 1280)
        assertEquals(576, w1)
        assertEquals(1280, h1)

        // 1080x1920 -> shortEdge 720 vs longEdge 1280 => both give 720x1280
        val (w2, h2) = FrameMath.computeScaledSize(1080, 1920, maxShortEdge = 720, maxLongEdge = 1280)
        assertEquals(720, w2)
        assertEquals(1280, h2)

        // Already small -> untouched
        val (w3, h3) = FrameMath.computeScaledSize(600, 1000, maxShortEdge = 720, maxLongEdge = 1280)
        assertEquals(600, w3)
        assertEquals(1000, h3)
    }

    @Test
    fun featureFlagsStoresOptionalGroundingModelConfig() {
        val flags = FeatureFlags(FeatureFlagsCapsuleTest.MemoryPrefs())
        assertFalse("Default grounding config should be unconfigured for fallback", flags.groundingConfig().isConfigured)

        flags.setGroundingConfig("https://example.local/v1", "ui-tars-1.5-7b", "sk-test", 4500L)
        val loaded = flags.groundingConfig()
        assertTrue(loaded.isConfigured)
        assertEquals("https://example.local/v1", loaded.baseUrl)
        assertEquals("ui-tars-1.5-7b", loaded.model)
        assertEquals(4500L, loaded.timeoutMs)
    }
}
