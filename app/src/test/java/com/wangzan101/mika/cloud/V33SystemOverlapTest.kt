package com.wangzan101.mika.cloud

import com.wangzan101.mika.cloud.V33SystemOverlap.Decision
import com.wangzan101.mika.cloud.V33SystemOverlap.Layer
import com.wangzan101.mika.cloud.V33SystemOverlap.Owner
import com.wangzan101.mika.cloud.V33SystemOverlap.Touch
import org.junit.Assert.assertEquals
import org.junit.Test

/** Pure admission rules, not simulated device acceptance. */
class V33SystemOverlapTest {
    private fun decision(
        layer:Layer, owner:Owner = Owner.UNREAD, touch:Touch = Touch.INTERSECTS,
        covers:Boolean = true, exclusive:Boolean = true, passive:Boolean = true, exact:Boolean = true,
    ) = V33SystemOverlap.decide(exact,exclusive,passive,layer,touch,covers,owner)

    @Test fun requiresExclusiveForegroundAndWindowOnlyCapture() {
        for (layer in Layer.entries) {
            assertEquals(Decision.REFUSE,decision(layer,Owner.SELF_BANNER,exact=false))
            assertEquals(Decision.REFUSE,decision(layer,Owner.SELF_BANNER,exclusive=false))
            assertEquals(Decision.REFUSE,decision(layer,Owner.SELF_BANNER,passive=false))
            assertEquals(Decision.REFUSE,decision(layer,Owner.SELF_BANNER,touch=Touch.EMPTY))
        }
    }

    @Test fun lowerWindowRequiresPositiveTargetCoverage() {
        assertEquals(Decision.BEHIND_TARGET,decision(Layer.BELOW))
        assertEquals(Decision.REFUSE,decision(Layer.BELOW,covers=false))
        assertEquals(Decision.REFUSE,decision(Layer.BELOW,touch=Touch.DISJOINT,covers=false))
    }

    @Test fun disjointTouchRegionAloneIsNotPixelProof() {
        for (owner in Owner.entries) {
            assertEquals(Decision.REFUSE,decision(Layer.SAME,owner))
            if (owner != Owner.SELF_BANNER) {
                assertEquals(Decision.REFUSE,decision(Layer.ABOVE,owner,Touch.DISJOINT))
                assertEquals(Decision.REFUSE,decision(Layer.ABOVE,owner))
            }
        }
        assertEquals(Decision.MASK_BANNER,decision(Layer.ABOVE,Owner.SELF_BANNER))
    }
}
