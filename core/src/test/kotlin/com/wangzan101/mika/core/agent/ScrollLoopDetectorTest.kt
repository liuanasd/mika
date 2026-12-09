package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrollLoopDetectorTest {
    private fun result(ok: Boolean = true, changed: Boolean? = null, scrolls: Int? = null) =
        ToolExecution(buildJsonObject {
            put("ok", ok)
            scrolls?.let { put("scrolls", it) }
        }, changed = changed)

    @Test fun readsAndIneffectiveTapsDoNotResetAndWarningFiresOnce() {
        val tracker = ScrollLoopDetector()
        assertFalse(tracker.feed(Verb.Scroll, result()))
        assertFalse(tracker.feed(Verb.Query, result()))
        assertFalse(tracker.feed(Verb.Tap, result(changed = false)))
        assertFalse(tracker.feed(Verb.Swipe, result()))
        assertTrue(tracker.feed(Verb.Scroll, result(ok = false)))
        assertFalse(tracker.feed(Verb.Scroll, result()))
    }

    @Test fun collectionCountsChildScrollsAndEffectiveNavigationResets() {
        val tracker = ScrollLoopDetector()
        assertFalse(tracker.feed(Verb.Collect, result(scrolls = 2)))
        assertTrue(tracker.feed(Verb.Scroll, result()))
        assertFalse(tracker.feed(Verb.Tap, result(changed = true)))
        assertFalse(tracker.feed(Verb.Collect, result(scrolls = 0)))
        assertTrue(tracker.feed(Verb.Collect, result(scrolls = 13)))
    }
}
