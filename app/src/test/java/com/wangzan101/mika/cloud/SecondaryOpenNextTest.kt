package com.wangzan101.mika.cloud

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class SecondaryOpenNextTest {
    private val row = PlanControl("e1", "", "标题", "TextView", false, false, false,
        "", null, false, "0", false, "")
    private val proof = SecondaryPolicy.Proof(7, 38, 11, 8, true, true, true, true, true)
    private fun frame(gate: VisualGate = VisualGate.ELIGIBLE, rows: List<PlanControl> = listOf(row)) =
        PlanFrame("test.source", "2", "native", 11, 55, rows, visualGate = gate, boundDisplay = 7)
    private fun proposal(frame: PlanFrame, type: String = "open_app", pkg: String = "test.other",
                         burst: Boolean = false) = PlanProposal(buildJsonObject {
        put("task_id", "task"); put("step", 3); put("frame_id", frame.id)
        put("action_id", "act_" + "1".repeat(32)); put("action_type", type); put("ttl_ms", 60_000)
        if (type == "open_app") put("package_name", pkg)
        if (type == "input_text") { put("target_ref", "e1"); put("text", "test") }
        if (burst) put("burst", buildJsonObject { put("exact_text", true) })
    }, "task", frame, 3)

    @Test fun freshPublicCrossAppProposalOffersNewObservationOnly() {
        for (gate in listOf(VisualGate.ELIGIBLE, VisualGate.CHECKABLE)) {
            val source = frame(gate)
            val decision = SecondaryGuard.nextAppHold(source, proposal(source), proof)
            assertEquals("HELD", decision.verdict)
            assertEquals("NATIVE_HOLD", decision.reason)
            assertTrue(decision.userMessage.contains("尚未打开"))
            assertTrue(decision.userMessage.contains("点继续后会重新查看主屏"))
        }
    }

    @Test fun neverConvertsMissingOwnershipOrAnUnrelatedActionIntoConsent() {
        val source = frame()
        for (observed in listOf(null, proof.copy(publicTree = false), proof.copy(bound = false),
                proof.copy(window = 12), proof.copy(display = 0), proof.copy(display = 8),
                proof.copy(task = -1), proof.copy(primaryFocused = false), proof.copy(focused = false),
                proof.copy(exclusive = false))) {
            assertEquals("SECONDARY_HANDOFF", SecondaryGuard.nextAppHold(source, proposal(source), observed).reason)
        }
        for (step in listOf(proposal(source, pkg = source.pkg), proposal(source, burst = true),
                proposal(source, "back"), proposal(source, "observe"))) {
            assertEquals("SECONDARY_HANDOFF", SecondaryGuard.nextAppHold(source, step, proof).reason)
        }
        val edit = frame(rows = listOf(row.copy(editable = true)))
        assertEquals("SECONDARY_HANDOFF", SecondaryGuard.nextAppHold(edit, proposal(edit, "input_text"), proof).reason)
    }

    @Test fun blocksEmptyPrivateAndIndeterminatePages() {
        val blocked = VisualGate.entries.filter { it != VisualGate.ELIGIBLE && it != VisualGate.CHECKABLE }
        for (source in blocked.map { frame(it) } + listOf(frame(rows = emptyList()),
                frame(rows = listOf(row.copy(editable = true))), frame(rows = listOf(row.copy(protectedParent = true))))) {
            val failure = SecondaryGuard.nextAppHold(source, proposal(source), proof)
            assertEquals("SECONDARY_HANDOFF", failure.reason)
            assertEquals("HELD", failure.verdict)
            assertFalse(failure.userMessage.contains("点继续"))
        }
    }
}
