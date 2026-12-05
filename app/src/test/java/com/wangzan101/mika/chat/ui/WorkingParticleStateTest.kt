package com.wangzan101.mika.chat.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkingParticleStateTest {
    @Test fun particlesActiveOnlyWhenTaskWorkingAndMotionAllowed() {
        assertFalse(WorkingParticleState.isActive(false, false, false, false, reduceMotion = false, scrolling = false))
        assertTrue(WorkingParticleState.isActive(true, false, false, false, reduceMotion = false, scrolling = false))
        assertTrue(WorkingParticleState.isActive(false, true, false, false, reduceMotion = false, scrolling = false))
        assertTrue(WorkingParticleState.isActive(false, false, true, false, reduceMotion = false, scrolling = false))
        assertTrue(WorkingParticleState.isActive(false, false, false, true, reduceMotion = false, scrolling = false))
        assertFalse(WorkingParticleState.isActive(true, true, true, true, reduceMotion = true, scrolling = false))
        assertFalse(WorkingParticleState.isActive(true, true, true, true, reduceMotion = false, scrolling = true))
    }
}
