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
    @Test fun statusBandNeedsAnIndependentOsHeightAndBoundedGrowth() {
        assertEquals(0,V33SystemOverlap.statusBand(0,75))
        assertEquals(108,V33SystemOverlap.statusBand(96,108))
        assertEquals(96,V33SystemOverlap.statusBand(96,145))
        assertEquals(96,V33SystemOverlap.statusBand(96,0))
    }

    @Test fun onlyBoundThinTopSystemBarsAreEligible() {
        val strip=V33SystemOverlap.shape(1080,2400,0,0,1080,104,3f)
        val trusted=V33SystemOverlap.Trust.VERIFIED
        val status=V33SystemOverlap.BarRole.STATUS
        fun accepts(s:V33SystemOverlap.Shape) = V33SystemOverlap.trustedStatus(trusted,status,s,true,true)
        assertEquals(true,accepts(strip))
        assertEquals(false,accepts(V33SystemOverlap.shape(1080,2400,0,0,1080,500,3f)))
        assertEquals(false,accepts(V33SystemOverlap.shape(1080,2400,0,0,1020,104,3f)))
        assertEquals(false,accepts(V33SystemOverlap.shape(1080,2400,0,1,1080,105,3f)))
        assertEquals(false,accepts(V33SystemOverlap.shape(1080,2400,0,2320,1080,2400,3f)))
        assertEquals(false,V33SystemOverlap.trustedStatus(trusted,status,strip,false,true))
        for(t in V33SystemOverlap.Trust.entries) if(t!=trusted)
            assertEquals(false,V33SystemOverlap.trustedStatus(t,status,strip,true,true))
        assertEquals(false,V33SystemOverlap.trustedStatus(trusted,V33SystemOverlap.BarRole.OTHER,strip,true,true))
        assertEquals(false,V33SystemOverlap.trustedStatus(trusted,V33SystemOverlap.BarRole.UNNAMED,strip,true,false))
        assertEquals(true,V33SystemOverlap.trustedStatus(trusted,V33SystemOverlap.BarRole.UNNAMED,strip,true,true))
    }

    @Test fun noChangeToDisplayFocusAndTouchRequirements() {
        fun decide(exact:Boolean=true,active:Boolean=true,passive:Boolean=true,touch:Touch=Touch.INTERSECTS) =
            V33SystemOverlap.decide(exact,active,passive,Layer.ABOVE,touch,true,Owner.OTHER,true)
        assertEquals(Decision.CROP_STATUS,decide())
        assertEquals(Decision.REFUSE,decide(exact=false))
        assertEquals(Decision.REFUSE,decide(active=false))
        assertEquals(Decision.REFUSE,decide(passive=false))
        assertEquals(Decision.REFUSE,decide(touch=Touch.DISJOINT))
    }
}
