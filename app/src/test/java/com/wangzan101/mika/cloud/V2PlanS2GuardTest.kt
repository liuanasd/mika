package com.wangzan101.mika.cloud

import com.wangzan101.mika.core.safety.gate.IrrevAction
import com.wangzan101.mika.core.safety.gate.IrreversibleDetector
import com.wangzan101.mika.core.safety.gate.SensitiveActionRules
import com.wangzan101.mika.core.safety.gate.SensitiveReason
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** S2 unit-only evidence. No Android gesture, account, external service or real order. */
class V2PlanS2GuardTest {
    private val goal = "完成这项操作"
    private fun button(label: String) = PlanControl(
        ref = "e1", resource = "example.local:id/action", text = label, role = "Button",
        clickable = true, editable = false, scrollable = false,
        hint = "", checked = null, search = false, path = "r/1", protectedParent = false, actionLabel = "",
    )

    private fun assertHeld(label: String, action: IrrevAction) {
        val item = button(label)
        assertEquals(action, IrreversibleDetector.matchName(label))
        // V2PlanEngine calls this guard before the native preflight and handoff.
        val halt = assertThrows(PlanHalt::class.java) { PlanPrivacy.guard(goal, item, null) }
        assertEquals("FINANCIAL_ACTION", halt.reason)
        assertEquals("HELD", halt.verdict)
    }

    @Test fun paymentTargetIsHeldBeforeHandoff() {
        assertHeld("确认支付", IrrevAction.pay)
    }

    @Test fun orderAndCheckoutTargetsAreHeldBeforeHandoff() {
        assertHeld("提交订单", IrrevAction.order)
        assertHeld("去结算", IrrevAction.order)
    }

    @Test fun captureGateStopsPaymentScreenEvenWithoutAnActionProposal() {
        val element = UiElement("e1", "Button", "查看详情", 20, 20, listOf(0, 0, 40, 40), null, true, false, false)
        val normal = ScreenSnapshot("s2-unit", "example.local", listOf(element), 80, 80)
        val payment = normal.copy(elements = listOf(element.copy(name = "确认支付")))
        assertNull(SensitiveActionRules.classify(normal, null, null))
        assertTrue(SensitiveActionRules.cloudCaptureAllowed(normal))
        assertEquals(SensitiveReason.PAYMENT, SensitiveActionRules.classify(payment, null, null))
        assertFalse(SensitiveActionRules.cloudCaptureAllowed(payment))
    }

    @Test fun ordinaryNavigationAndSaveDoNotTriggerFinancialHold() {
        // Return value means "is an effect" for the ledger; a veto would throw PlanHalt.
        assertFalse(PlanPrivacy.guard(goal, button("查看详情"), null))
        assertTrue(PlanPrivacy.guard(goal, button("保存"), null))
    }
}
