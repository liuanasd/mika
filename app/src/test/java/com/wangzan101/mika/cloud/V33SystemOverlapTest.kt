package com.wangzan101.mika.cloud

import com.wangzan101.mika.cloud.V33SystemOverlap.BarRole
import com.wangzan101.mika.cloud.V33SystemOverlap.Trust
import com.wangzan101.mika.cloud.V33SystemOverlap.Strip
import com.wangzan101.mika.cloud.V33SystemOverlap.Triplet
import com.wangzan101.mika.cloud.V33SystemOverlap.Bottom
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

    @Test fun ownersAndExactRolesAreNotInterchangeable() {
        val vendor=V33SystemOverlap.GESTURE_UI
        val platform=V33SystemOverlap.SYSTEM_UI
        assertEquals(BarRole.GESTURE_LEFT,V33SystemOverlap.role(vendor,"SideSlideGestureBar-Left"))
        assertEquals(BarRole.GESTURE_RIGHT,V33SystemOverlap.role(vendor,"SideSlideGestureBar-Right"))
        assertEquals(BarRole.GESTURE_BOTTOM,V33SystemOverlap.role(vendor,"SideSlideGestureBar-Bottom"))
        assertEquals(BarRole.NAVIGATION,V33SystemOverlap.role(platform,"NavigationBar0"))
        for(owner in listOf(platform,"com.example.overlay",vendor+".proxy"))
            assertEquals(BarRole.OTHER,V33SystemOverlap.role(owner,"SideSlideGestureBar-Bottom"))
        for(title in listOf(null,"StatusBar","NavigationBar","SideSlideGestureBar-Left ","SideSlideGestureBar"))
            assertEquals(BarRole.OTHER,V33SystemOverlap.role(vendor,title))
    }

    @Test fun narrowStripsAcceptOnlyTheirEdgeAndBoundedEndGaps() {
        fun accepts(role:BarRole,l:Int,t:Int,r:Int,b:Int) = V33SystemOverlap.trustedGesture(
            Trust.VERIFIED,role,V33SystemOverlap.shape(1440,3200,l,t,r,b,3f),true)
        assertEquals(true,accepts(BarRole.GESTURE_BOTTOM,0,3128,1440,3200))
        assertEquals(true,accepts(BarRole.GESTURE_LEFT,0,144,96,3128))
        assertEquals(true,accepts(BarRole.GESTURE_RIGHT,1344,144,1440,3128))
        assertEquals(true,accepts(BarRole.NAVIGATION,0,0,96,3200))
        assertEquals(false,accepts(BarRole.GESTURE_BOTTOM,0,3128,1439,3200))
        assertEquals(false,accepts(BarRole.GESTURE_BOTTOM,0,2800,1440,3200))
        assertEquals(false,accepts(BarRole.GESTURE_BOTTOM,0,0,1440,72))
        assertEquals(false,accepts(BarRole.GESTURE_RIGHT,0,144,96,3128))
        assertEquals(false,accepts(BarRole.GESTURE_LEFT,1,144,96,3128))
        assertEquals(false,accepts(BarRole.GESTURE_LEFT,0,144,215,3128))
        assertEquals(false,accepts(BarRole.GESTURE_LEFT,0,550,96,3128))
        assertEquals(false,accepts(BarRole.GESTURE_LEFT,0,144,96,2760))
        assertEquals(false,accepts(BarRole.GESTURE_LEFT,0,144,96,3201))
    }

    @Test fun gesturesRequireIndependentRootAndAuthorityAndStillRespectFocus() {
        val shape=V33SystemOverlap.shape(1080,2400,0,96,72,2340,2.5f)
        fun trusted(t:Trust, root:Boolean) = V33SystemOverlap.trustedGesture(t,BarRole.GESTURE_LEFT,shape,root)
        for(t in Trust.entries) if(t!=Trust.VERIFIED) assertEquals(false,trusted(t,true))
        assertEquals(false,trusted(Trust.VERIFIED,false))
        fun decide(exact:Boolean=true,exclusive:Boolean=true,passive:Boolean=true,touch:Touch=Touch.INTERSECTS) =
            V33SystemOverlap.decide(exact,exclusive,passive,Layer.ABOVE,touch,true,Owner.OTHER,
                trustedGesture=trusted(Trust.VERIFIED,true))
        assertEquals(Decision.CROP_GESTURE,decide())
        assertEquals(Decision.REFUSE,decide(exact=false))
        assertEquals(Decision.REFUSE,decide(exclusive=false))
        assertEquals(Decision.REFUSE,decide(passive=false))
        assertEquals(Decision.REFUSE,decide(touch=Touch.DISJOINT))
    }

    private fun strip(id:Int,l:Int,t:Int,r:Int,b:Int,owner:String=V33SystemOverlap.GESTURE_UI,
                      authority:Trust=Trust.VERIFIED,role:BarRole=BarRole.OTHER,
                      root:Boolean=true,rectangle:Boolean=true) =
        Strip.verified(id,owner,authority,role,root,rectangle,1440,3200,4f,l,t,r,b)
    private val left=strip(1,0,144,96,3128)
    private val right=strip(2,1344,144,1440,3128)
    private val bottom=strip(3,0,3128,1440,3200)
    private fun triplet(vararg bars:Strip?) = V33SystemOverlap.triplet(1440,3200,bars.toList())

    @Test fun unknownTitleCannotBecomeAnIndividualWindowGrant() {
        fun decide(bar:Strip?,exclusive:Boolean=true,passive:Boolean=true,exact:Boolean=true) =
            V33SystemOverlap.decide(exact,exclusive,passive,Layer.ABOVE,Touch.INTERSECTS,true,Owner.OTHER,strip=bar)
        assertEquals(Decision.PENDING_TRIPLET,decide(bottom))
        assertEquals(Decision.REFUSE,decide(bottom,exclusive=false))
        assertEquals(Decision.REFUSE,decide(bottom,passive=false))
        assertEquals(Decision.REFUSE,decide(bottom,exact=false))
        assertEquals(Decision.REFUSE,decide(strip(3,0,3128,1440,3200,owner=V33SystemOverlap.SYSTEM_UI)))
        assertEquals(Decision.REFUSE,decide(strip(3,0,3128,1440,3200,owner="com.example.fake")))
        assertEquals(Decision.REFUSE,decide(strip(3,0,3128,1440,3200,role=BarRole.GESTURE_LEFT)))
        assertEquals(Decision.REFUSE,decide(strip(3,0,3128,1440,3200,root=false)))
        assertEquals(Decision.REFUSE,decide(strip(3,0,3128,1440,3200,rectangle=false)))
        for(t in Trust.entries) if (t!=Trust.VERIFIED)
            assertEquals(Decision.REFUSE,decide(strip(3,0,3128,1440,3200,authority=t)))
    }

    @Test fun requireExactlyThreeIndependentVerifiedWindows() {
        assertEquals(Triplet.CROP,triplet(bottom,right,left))
        assertEquals(Triplet.COUNT,triplet(bottom))
        assertEquals(Triplet.COUNT,triplet(left,right))
        assertEquals(Triplet.COUNT,triplet(left,right,bottom,null))
        assertEquals(Triplet.SOURCE,triplet(left,right,null))
        assertEquals(Triplet.DUPLICATE,triplet(left,right,strip(2,0,3128,1440,3200)))
        assertEquals(Triplet.SHAPE,triplet(left,bottom,strip(2,0,144,96,3128)))
    }

    @Test fun refuseBrokenJoinsUnequalWidthsAndExcessiveCombinedArea() {
        assertEquals(Triplet.SEAM,triplet(left,right,strip(3,0,3127,1440,3200)))
        assertEquals(Triplet.SEAM,triplet(left,right,strip(3,0,3129,1440,3200)))
        assertEquals(Triplet.SEAM,triplet(left,strip(2,1344,145,1440,3128),bottom))
        assertEquals(Triplet.SEAM,triplet(strip(1,0,144,95,3128),right,bottom))
        assertEquals(Triplet.AREA,triplet(strip(1,0,144,120,2980),strip(2,1320,144,1440,2980),
            strip(3,0,2980,1440,3200)))
    }

    @Test fun onlyOneAuthenticatedUncoveredBottomStripCanUseTheNarrowExclusion() {
        fun rule(vararg strips:Strip?,role:BarRole=BarRole.OTHER,mask:Boolean=false) =
            V33SystemOverlap.singleBottom(1440,3200,3f,strips.toList(),role,mask)
        assertEquals(Bottom.CROP,rule(bottom))
        assertEquals(Bottom.SHAPE,rule(left))
        assertEquals(Bottom.SHAPE,rule(right))
        assertEquals(Bottom.EXTRA,rule(bottom,null))
        assertEquals(Bottom.EXTRA,rule(left,bottom))
        assertEquals(Bottom.EXTRA,rule(bottom,mask=true))
        assertEquals(Bottom.SOURCE,rule(null))
        assertEquals(Bottom.SOURCE,rule(strip(1,0,3100,1440,3172)))
        assertEquals(Bottom.SOURCE,rule(strip(1,0,3128,1400,3200)))
        assertEquals(Bottom.SOURCE,rule(strip(1,0,3128,1440,3200,root=false)))
        assertEquals(Bottom.SOURCE,rule(strip(1,0,3128,1440,3200,owner=V33SystemOverlap.SYSTEM_UI)))
        assertEquals(Bottom.SHAPE,rule(bottom,role=BarRole.NAVIGATION))
    }

    @Test fun singleBottomMustMeetAllThreeIndependentThicknessCaps() {
        fun rule(w:Int,h:Int,d:Float,depth:Int):Bottom {
            val bar=Strip.verified(1,V33SystemOverlap.GESTURE_UI,Trust.VERIFIED,BarRole.OTHER,
                true,true,w,h,d,0,h-depth,w,h)
            return V33SystemOverlap.singleBottom(w,h,d,listOf(bar),BarRole.OTHER,false)
        }
        assertEquals(Bottom.CROP,rule(1440,3200,4f,90))
        assertEquals(Bottom.DEPTH,rule(1440,3200,4f,91))
        assertEquals(Bottom.DEPTH,rule(1440,1920,4f,61))
        assertEquals(Bottom.DEPTH,rule(1440,3200,2f,65))
        assertEquals(Bottom.CROP,rule(1080,2400,3f,54))
    }
}
