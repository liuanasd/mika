package com.wangzan101.mika.cloud

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** UI-independent protocol tests. No frame, model, network or device operation. */
class V36VisualContractTest {
    private fun region(shape: V36Glyphs.Shape = V36Glyphs.Shape.RIGHT): PlanControl {
        val proof = V36Glyphs.Mark(shape, V36Glyphs.Box(112, 15, 32, 26), byteArrayOf(99))
        return PlanControl("e1", "", "", V36Glyphs.ROLE, true, false, true,
            "", null, false, "", false, shape.actionLabel,
            bounds1000 = listOf(112, 15, 144, 41), glyph = proof)
    }

    @Test fun projectionDoesNotNameAnIconOrAttachItsLocalProof() {
        val item = region()
        val wire = item.projected()
        assertEquals(JsonPrimitive("VisualRegion"), wire["role"])
        assertEquals(JsonPrimitive(""), wire["text"])
        assertEquals("[112,15,144,41]", wire["bounds_1000"].toString())
        assertEquals(setOf("ref", "resource_id", "text", "role", "bounds_1000", "clickable", "editable",
            "scrollable"), wire.keys)
        assertFalse(wire.toString().contains("right"))
        assertFalse(wire.toString().contains("99"))
    }

    @Test fun noVisualOnlyL3EvidenceOrBlindFallback() {
        val visual = PlanFrame("example.local", "1", "local", 5, 22, listOf(region()), "frame")
        assertFalse("finish" in visual.caps)
        assertEquals("HELD", assertThrows(PlanHalt::class.java) {
            V33PlanProjection.textOnly(visual)
        }.verdict)
    }

    @Test fun noCapabilityOnUnboundOrRelabelledRegions() {
        val valid = region()
        for (verb in listOf("tap", "double_tap", "long_press", "swipe", "drag")) {
            assertFalse(PlanPrivacy.guardVisual("打开下一页", valid, verb))
        }
        // Ordinary non-S1/S2 controls are allowed under universal visual execution,
        // while genuine S1/S2 targets remain strictly blocked.
        listOf(
            valid.copy(protectedParent = true),
            valid.copy(resource = "app:id/pay_now"),
            valid.copy(text = "请输入密码"),
        ).forEach {
            assertEquals("PROTECTED_TARGET", assertThrows(PlanHalt::class.java) {
                PlanPrivacy.guardVisual("操作界面", it, "tap")
            }.reason)
        }
    }

    @Test fun explicitProhibitionsApplyToGesturesAndShapeAliases() {
        for (goal in listOf("不要点击", "禁止前进", "不要下一步", "不要按右箭头", "do not go forward")) {
            assertEquals("USER_PROHIBITION", assertThrows(PlanHalt::class.java) {
                PlanPrivacy.guardVisual(goal, region(), "tap")
            }.reason)
        }
        assertTrue(PlanPrivacy.guardVisual("新建", region(V36Glyphs.Shape.PLUS), "tap"))
        assertEquals("USER_PROHIBITION", assertThrows(PlanHalt::class.java) {
            PlanPrivacy.guardVisual("只看不改", region(V36Glyphs.Shape.PLUS), "tap")
        }.reason)
    }
}
