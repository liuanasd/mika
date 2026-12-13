package com.wangzan101.mika.cloud

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V33ReadFenceTest {
    private val identity = Any()
    private val connection = Any()
    private fun fence() = V33ReadFence(identity, connection, 10L, 2L, "digest")

    @Test fun onlyOneProvenGenerationRaceBeforePlanning() {
        val f = fence()
        for (reason in CaptureDetail.entries) if (reason != CaptureDetail.GENERATION_CHANGED)
            assertFalse(f.retry(reason, true, true))
        assertFalse(f.retry(null, true, true))
        assertFalse(f.retry(CaptureDetail.GENERATION_CHANGED, false, true))
        assertFalse(f.retry(CaptureDetail.GENERATION_CHANGED, true, false))
        assertTrue(f.retry(CaptureDetail.GENERATION_CHANGED, true, true))
        assertFalse(f.retry(CaptureDetail.GENERATION_CHANGED, true, true))
    }

    @Test fun principalAndTitleCannotChangeOrDisappear() {
        val f = fence()
        assertTrue(f.matches(identity, connection, 10L, 2L, "digest"))
        assertFalse(f.matches(Any(), connection, 10L, 2L, "digest"))
        assertFalse(f.matches(identity, Any(), 10L, 2L, "digest"))
        assertFalse(f.matches(identity, connection, 11L, 2L, "digest"))
        assertFalse(f.matches(identity, connection, 10L, 3L, "digest"))
        assertFalse(f.matches(identity, connection, 10L, 2L, "other"))
        assertFalse(f.matches(identity, connection, 10L, 2L, null))
        assertFalse(V33ReadFence(null, null, null, 2L, null).matches(null, null, null, 2L, null))
    }
}
