package com.wangzan101.mika.capsule

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryPreviewLifecycleTest {
    @Test
    fun defaultHiddenStopsCopyWithoutStoppingTask() {
        val lc = SecondaryPreviewLifecycle()
        lc.onTaskStarted()
        assertTrue(lc.taskRunning)
        assertFalse(lc.previewVisible)
        assertFalse(lc.surfaceAttached)
        assertFalse(lc.pollingActive)

        lc.onExpandPreview()
        assertTrue(lc.surfaceAttached)

        lc.onCollapsePreview()
        assertTrue(lc.taskRunning)
        assertFalse(lc.surfaceAttached)
        assertFalse(lc.pollingActive)
    }

    @Test
    fun stopTaskReleasesAllResources() {
        val lc = SecondaryPreviewLifecycle()
        lc.onTaskStarted()
        lc.onExpandPreview()
        lc.onTaskStopped()
        assertFalse(lc.taskRunning)
        assertFalse(lc.virtualDisplayAllocated)
        assertFalse(lc.surfaceAttached)
    }
}