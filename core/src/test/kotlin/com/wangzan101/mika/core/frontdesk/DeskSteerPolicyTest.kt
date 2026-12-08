package com.wangzan101.mika.core.frontdesk

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeskSteerPolicyTest {
    @Test
    fun acceptsFollowUpRedirectsAndRejectsPureCancelStatusOrAck() {
        assertTrue(DeskSteerPolicy.shouldFastSteer("改成搜小米15"))
        assertTrue(DeskSteerPolicy.shouldFastSteer("别点这个，先返回首页"))
        assertTrue(DeskSteerPolicy.shouldFastSteer("先停一下，换一家店看看"))
        assertTrue(DeskSteerPolicy.shouldFastSteer("顺便看看评论和价格"))

        assertFalse(DeskSteerPolicy.shouldFastSteer("   "))
        assertFalse(DeskSteerPolicy.shouldFastSteer("别做了"))
        assertFalse(DeskSteerPolicy.shouldFastSteer("取消！"))
        assertFalse(DeskSteerPolicy.shouldFastSteer("stop"))
        assertFalse(DeskSteerPolicy.shouldFastSteer("进度怎么样？"))
        assertFalse(DeskSteerPolicy.shouldFastSteer("好了吗"))
        assertFalse(DeskSteerPolicy.shouldFastSteer("好的"))
        assertFalse(DeskSteerPolicy.shouldFastSteer("ok"))
    }
}
