package com.wangzan101.mika.chat.ui

import com.wangzan101.mika.capsule.TouchRippleMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MicroAnimationStateTest {

    @Test
    fun thinkingParticlePoolReusesFixedSlotsWithoutReallocation() {
        val pool = ThinkingParticlePool(THINKING_PARTICLE_POOL_SIZE)
        assertEquals(20, pool.size)
        val initialRefs = pool.items.copyOf()

        repeat(240) {
            pool.step(0.016f)
        }

        for (i in 0 until pool.size) {
            assertSame("Particle slot $i must reuse pre-allocated instance", initialRefs[i], pool.items[i])
            val p = pool.items[i]
            assertTrue("xNorm out of bounds: ${p.xNorm}", p.xNorm in -0.06f..1.06f)
            assertTrue("yNorm out of bounds: ${p.yNorm}", p.yNorm in -0.11f..1.05f)
            assertTrue("ageSec exceeds lifeSec: ${p.ageSec}/${p.lifeSec}", p.ageSec <= p.lifeSec)
        }
    }

    @Test
    fun thinkingAnimationStopsImmediatelyOnCollapseHiddenOrBackground() {
        assertTrue(
            WorkingParticleState.shouldAnimateThinking(
                live = true,
                visible = true,
                lifecycleStarted = true,
                reduceMotion = false,
            ),
        )
        assertFalse(
            WorkingParticleState.shouldAnimateThinking(
                live = false,
                visible = true,
                lifecycleStarted = true,
                reduceMotion = false,
            ),
        )
        assertFalse(
            WorkingParticleState.shouldAnimateThinking(
                live = true,
                visible = false,
                lifecycleStarted = true,
                reduceMotion = false,
            ),
        )
        assertFalse(
            WorkingParticleState.shouldAnimateThinking(
                live = true,
                visible = true,
                lifecycleStarted = false,
                reduceMotion = false,
            ),
        )
        assertFalse(
            WorkingParticleState.shouldAnimateThinking(
                live = true,
                visible = true,
                lifecycleStarted = true,
                reduceMotion = true,
            ),
        )
    }

    @Test
    fun touchRippleCurveExpandsMonotonicallyWithElasticDotOvershoot() {
        assertEquals(0f, TouchRippleMath.dotScale(0f), 0.001f)
        assertTrue(
            "Expected elastic overshoot ~1.15f at early phase, got ${TouchRippleMath.dotScale(0.25f)}",
            TouchRippleMath.dotScale(0.25f) in 1.10f..1.18f,
        )
        assertEquals(1f, TouchRippleMath.dotScale(1f), 0.001f)

        assertEquals(6f, TouchRippleMath.ringRadiusDp(0f), 0.001f)
        assertTrue(TouchRippleMath.ringRadiusDp(0.5f) > TouchRippleMath.ringRadiusDp(0.2f))
        assertEquals(38f, TouchRippleMath.ringRadiusDp(1f), 0.001f)

        assertTrue(TouchRippleMath.ringAlpha(0f) > 0.8f)
        assertEquals(0f, TouchRippleMath.ringAlpha(1f), 0.001f)
    }
}
