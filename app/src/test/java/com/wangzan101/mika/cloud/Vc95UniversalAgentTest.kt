package com.wangzan101.mika.cloud

import com.wangzan101.mika.settings.SafetyPolicy
import com.wangzan101.mika.settings.SafetyPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class Vc95UniversalAgentTest {

    @After
    fun tearDown() {
        SafetyPreferences.overrideForTest(SafetyPolicy())
    }

    @Test
    fun guardVisualAllowsAllUniversalGesturesOnOrdinaryNativeAndVisualControls() {
        SafetyPreferences.overrideForTest(SafetyPolicy(allowS1 = false, allowS2 = false, allowS3 = false))
        val nativeJobCard = PlanControl(
            ref = "e1",
            resource = "com.hpbr.bosszhipin:id/cl_card_container",
            text = "c++开发实习生 200元/天",
            role = "ViewGroup",
            clickable = false,
            editable = false,
            scrollable = false,
            hint = "",
            checked = null,
            search = false,
            path = "r/0/1/2",
            protectedParent = false,
            actionLabel = "",
            bounds1000 = listOf(40, 200, 960, 420),
        )
        for (action in listOf("tap", "double_tap", "long_press", "swipe", "drag", "multi_touch", "scroll", "back", "home", "open_app", "wait")) {
            PlanPrivacy.guardVisual("打开BOSS直聘查看c++实习生详情", nativeJobCard, action)
        }
        // Editable search box with native resource ID must also pass guardVisual for input_text.
        val searchBox = nativeJobCard.copy(
            ref = "e2",
            resource = "com.android.settings:id/search_src_text",
            text = "",
            role = "EditText",
            editable = true,
            search = true,
        )
        assertFalse(PlanPrivacy.guardVisual("在设置里搜索蓝牙", searchBox, "input_text", "蓝牙"))

        // S1/S2/S3 redlines remain strictly enforced when switches are off:
        val payButton = nativeJobCard.copy(ref = "e3", text = "确认支付 99元")
        try {
            PlanPrivacy.guardVisual("查看订单", payButton, "tap")
            fail("Expected S2 financial action to be blocked")
        } catch (e: PlanHalt) {
            assertEquals("FINANCIAL_ACTION", e.reason)
        }

        try {
            PlanPrivacy.guardVisual("打开BOSS直聘，不要点击立即沟通", nativeJobCard.copy(text = "立即沟通"), "tap")
            fail("Expected S3 explicit user prohibition to be blocked")
        } catch (e: PlanHalt) {
            assertEquals("USER_PROHIBITION", e.reason)
        }
    }

    @Test
    fun evaluateVisualGateDoesNotBlockOrdinaryRowsOrNonS1Nodes() {
        val normalNodes = listOf(
            V2PlanScreen.NodeGateInput(
                isPassword = false,
                directlyBlocked = true,
                protectedNode = true,
                protectedPaneTitle = false,
            ),
        )
        assertEquals(
            VisualGate.ELIGIBLE,
            V2PlanScreen.evaluateVisualGate(
                sdkInt = 35,
                privateApp = false,
                canShare = true,
                allowS1 = false,
                nodes = normalNodes,
            ),
        )
        // True S1 password still blocked when allowS1=false.
        assertEquals(
            VisualGate.PASSWORD,
            V2PlanScreen.evaluateVisualGate(
                sdkInt = 35,
                privateApp = false,
                canShare = true,
                allowS1 = false,
                nodes = listOf(V2PlanScreen.NodeGateInput(isPassword = true)),
            ),
        )
    }

    @Test
    fun nonDashboardFrameAdvertisesFullUniversalGestureCapabilities() {
        val frame = PlanFrame(
            pkg = "com.hpbr.bosszhipin",
            version = "1",
            stamp = "abc",
            window = 1,
            generation = 1L,
            items = emptyList(),
            id = "00000000000000000000000000000001",
            foreground = null,
            nodeCount = 0,
            visualGate = VisualGate.ELIGIBLE,
        )
        for (cap in listOf("open_app", "tap", "double_tap", "long_press", "swipe", "drag", "multi_touch", "scroll", "input_text", "back", "home", "wait", "fail")) {
            assertTrue("Expected capability '$cap' in ${frame.caps}", cap in frame.caps)
        }
    }
}
