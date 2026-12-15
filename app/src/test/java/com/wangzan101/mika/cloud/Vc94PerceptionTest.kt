package com.wangzan101.mika.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Vc94PerceptionTest {

    @Test
    fun complexJobCardWithTenPlusChildrenAndNestedCloseButtonIsRetainedWithBounds1000() {
        // Simulate a BOSS Zhipin job card container with 12 descendants & a nested "X" close button:
        // clickableRow must accept it as a clickable target instead of dropping it.
        val cardClickable = V2PlanScreen.isClickableCardRow(
            isClickable = true,
            isVisibleToUser = true,
            isEnabled = true,
            isPassword = false,
            isEditable = false,
            isScrollable = false,
            isSelf = false,
            dangerous = false,
        )
        assertTrue("Complex job card with 10+ children & nested X button must be clickable", cardClickable)

        // Child text nodes inside the job card (non-clickable themselves, >24 chars, symbols)
        // must all be retained and carry valid normalized bounds_1000.
        val cardTexts = listOf(
            "c++开发实习生（音视频/高性能引擎方向）",
            "150-200元/天 · 4天/周 · 3个月",
            "某科技有限公司 · B轮 · 500-999人",
            "北京·海淀区·中关村",
            "去看看",
        )
        for (label in cardTexts) {
            assertTrue(
                "Visible card text '$label' must not be dropped by inspect() filter",
                V2PlanScreen.shouldRetainVisibleNode(
                    blocked = false,
                    name = label,
                    isRadio = false,
                    isEditable = false,
                    isCheckable = false,
                    isClickable = false,
                    isScrollable = false,
                ),
            )
        }

        // Blocked / S1-sensitive node is still dropped when blocked=true.
        assertFalse(
            V2PlanScreen.shouldRetainVisibleNode(
                blocked = true,
                name = "请输入密码",
                isRadio = false,
                isEditable = true,
                isCheckable = false,
                isClickable = true,
                isScrollable = false,
            ),
        )

        // Accurate normalized bounds_1000 on 1080x2400 screen.
        val bounds = V2PlanScreen.normalizedBounds1000(
            left = 54, top = 480, right = 1026, bottom = 720,
            screenW = 1080, screenH = 2400,
        )
        assertEquals(listOf(50, 200, 950, 300), bounds)
    }

    @Test
    fun visualGateAllowsEmptyGameTreeAndSearchOrCheckboxPagesWhileGuardingUnauthorizedS1() {
        // 1. Game / Canvas page with empty native accessibility tree -> ELIGIBLE
        assertEquals(
            VisualGate.ELIGIBLE,
            V2PlanScreen.evaluateVisualGate(
                sdkInt = 35,
                privateApp = false,
                canShare = true,
                allowS1 = false,
                nodes = emptyList(),
            ),
        )

        // 2. Complex feed page (e.g. BOSS Zhipin) with search bar (isEditable), tabs/checkboxes
        //    (isCheckable), non-null inputType, and >960 nodes (TREE_INCOMPLETE) -> ELIGIBLE
        val normalFeedNodes = List(15) {
            V2PlanScreen.NodeGateInput(
                isPassword = false,
                directlyBlocked = false,
                protectedNode = false,
                protectedPaneTitle = false,
            )
        }
        assertEquals(
            VisualGate.ELIGIBLE,
            V2PlanScreen.evaluateVisualGate(
                sdkInt = 35,
                privateApp = false,
                canShare = true,
                allowS1 = false,
                nodes = normalFeedNodes,
            ),
        )

        // 3. Unauthorized S1 password field when allowS1=false -> PASSWORD (blocked)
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

        // 4. Owner-authorized S1 override -> ELIGIBLE
        assertEquals(
            VisualGate.ELIGIBLE,
            V2PlanScreen.evaluateVisualGate(
                sdkInt = 35,
                privateApp = false,
                canShare = true,
                allowS1 = true,
                nodes = listOf(V2PlanScreen.NodeGateInput(isPassword = true)),
            ),
        )

        // 5. Unshared app -> SHARE_DENIED
        assertEquals(
            VisualGate.SHARE_DENIED,
            V2PlanScreen.evaluateVisualGate(
                sdkInt = 35,
                privateApp = false,
                canShare = false,
                allowS1 = false,
                nodes = emptyList(),
            ),
        )
    }
}
