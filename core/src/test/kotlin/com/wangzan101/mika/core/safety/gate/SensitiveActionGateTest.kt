package com.wangzan101.mika.core.safety.gate

import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement
import org.junit.Assert.*
import org.junit.Test

class SensitiveActionGateTest {
    private class Store : PendingActionStore {
        val rows = mutableMapOf<String, PendingAction>()
        @Synchronized override fun putIf(id: String, expected: PendingActionStatus?, value: PendingAction): Boolean {
            if (rows[id]?.status != expected) return false
            rows[id] = value
            return true
        }
    }
    private val store = Store()
    private var clock = 100L
    private val gate = SensitiveActionGate("run1", store, { clock }, 50L)
    private fun action(reason: SensitiveReason = SensitiveReason.DESTRUCTIVE) = gate.open(3, "pageA", reason)
    private fun element(name: String = "Open item") = UiElement("@e1", "button", name, 1, 1,
        listOf(0, 0, 2, 2), null, true, false, false)
    private fun screen(element: UiElement = element()) = ScreenSnapshot("ephemeral", "test.example", listOf(element), 4, 4)

    @Test fun noSensitiveReasonCanReleaseOriginalEvenWithExactApproval() {
        for (reason in SensitiveReason.entries) {
            assertTrue(reason.humanOnly)
            for (release in HumanRelease.entries) {
                for (sig in listOf("pageA", "pageB", null)) {
                    val p = action(reason)
                    val expected = when (release) {
                        HumanRelease.DENIED -> GateResolution.CANCELLED
                        HumanRelease.UNAVAILABLE -> GateResolution.UNAVAILABLE
                        else -> GateResolution.REOBSERVE
                    }
                    assertEquals(expected, gate.resolve(p, release, sig))
                    assertNotEquals(PendingActionStatus.CLAIMED, store.rows[p.id]?.status)
                    assertEquals(GateResolution.UNAVAILABLE, gate.resolve(p, HumanRelease.APPROVE_ORIGINAL, "pageA"))
                }
            }
        }
    }

    @Test fun historicalClaimedRecordCannotReopen() {
        val p = action(SensitiveReason.ACCOUNT_SECURITY)
        assertTrue(store.putIf(p.id, PendingActionStatus.AWAITING_HUMAN, p.copy(status = PendingActionStatus.CLAIMED)))
        assertEquals(GateResolution.UNAVAILABLE, gate.resolve(p, HumanRelease.APPROVE_ORIGINAL, "pageA"))
    }

    @Test fun classifiedSensitiveActionCannotClaimJournal() = kotlinx.coroutines.runBlocking {
        val guarded = SensitiveActionGate("r", Store(), journal = object : SensitiveActionJournal {
            override suspend fun claim(runId: String, kind: SensitiveReason, targetDigest: String): String? = error("sensitive claim is prohibited")
            override suspend fun markOutcomeUnknown(runId: String, key: String) = Unit
        })
        for (reason in SensitiveReason.entries) assertNull(guarded.claimJournal(reason, "page", "target"))
    }

    @Test fun pageChangeNeverReplays() {
        val p = action()
        assertEquals(GateResolution.REOBSERVE, gate.resolve(p, HumanRelease.APPROVE_ORIGINAL, "pageB"))
        assertEquals(GateResolution.UNAVAILABLE, gate.resolve(p, HumanRelease.APPROVE_ORIGINAL, "pageA"))
    }

    @Test fun expiryCancelsWithDeadlineTakingPrecedenceOverExplicitApproval() {
        val p = action()
        clock = p.expiresAt
        assertEquals(GateResolution.CANCELLED, gate.resolve(p, HumanRelease.APPROVE_ORIGINAL, "pageA"))
        assertEquals(PendingActionStatus.CANCELLED, store.rows[p.id]?.status)
    }

    @Test fun humanOnlyAndManualHandbackDoNotReplay() {
        val p = action(SensitiveReason.CREDENTIAL)
        assertEquals(GateResolution.REOBSERVE, gate.resolve(p, HumanRelease.APPROVE_ORIGINAL, "pageA"))
        assertEquals(GateResolution.REOBSERVE, gate.resolve(action(), HumanRelease.HANDLED_OR_REOBSERVE, "pageA"))
    }

    @Test fun interruptionAndMissingChannelCannotBeUsedAsApproval() {
        val p = action()
        gate.cancel(p)
        assertEquals(PendingActionStatus.CANCELLED, store.rows[p.id]?.status)
        assertEquals(GateResolution.UNAVAILABLE, gate.resolve(p, HumanRelease.APPROVE_ORIGINAL, "pageA"))
        val q = action()
        assertEquals(GateResolution.UNAVAILABLE, gate.resolve(q, HumanRelease.UNAVAILABLE, null))
        assertEquals(PendingActionStatus.CANCELLED, store.rows[q.id]?.status)
    }

    @Test fun rulesUseUiSemanticsAndIgnoreOrdinaryNavigation() {
        val protected = screen().copy(protected = true)
        val password = element().copy(editable = true, secret = true)
        assertEquals(SensitiveReason.PROTECTED_SCREEN, SensitiveActionRules.classify(protected, null, null))
        assertEquals(SensitiveReason.CREDENTIAL, SensitiveActionRules.classify(screen(password), password, null))
        assertEquals(SensitiveReason.PAYMENT, SensitiveActionRules.classify(screen(), null, IrrevAction.order))
        assertEquals(SensitiveReason.PAYMENT, SensitiveActionRules.classify(screen(), null, null, "Confirm transfer"))
        assertEquals(SensitiveReason.DESTRUCTIVE, SensitiveActionRules.classify(screen(), null, null, "Delete item"))
        assertEquals(SensitiveReason.ACCOUNT_SECURITY, SensitiveActionRules.classify(screen(), null, null, "Change your email"))
        assertEquals(SensitiveReason.OUTBOUND_BULK, SensitiveActionRules.classify(screen(), null, null, "Send to all"))
        assertNull(SensitiveActionRules.classify(screen(), null, null, "Open item"))
    }

    @Test fun signatureIgnoresRefButChangesWithMeaningfulPageState() {
        val s = screen()
        assertEquals(SensitiveActionRules.signature(s), SensitiveActionRules.signature(
            s.copy(snapshotId = "new", elements = listOf(element().copy(ref = "@e99")))))
        assertNotEquals(SensitiveActionRules.signature(s), SensitiveActionRules.signature(screen(element("New page"))))
        assertNull(SensitiveActionRules.signature(s.copy(changedDuringRead = true)))
    }

    @Test fun redactsRectanglesWithoutMutatingOriginalAndFailsClosed() {
        val white = -1
        val image = IntArray(16) { white }
        val redacted = SensitiveFrameRedaction.redact(screen(), 4, 4, image, listOf(RedactionRect(1, 1, 3, 2)))!!
        assertEquals(listOf(5, 6), redacted.indices.filter { redacted[it] == 0xff000000.toInt() })
        assertTrue(image.all { it == white })
        assertNull(SensitiveFrameRedaction.redact(screen().copy(protected = true), 4, 4, image, emptyList()))
        assertNull(SensitiveFrameRedaction.redact(screen(element("Password").copy(editable = true)), 4, 4, image, emptyList()))
        assertNull(SensitiveFrameRedaction.redact(screen(), 4, 4, image, listOf(RedactionRect(-1, 1, 3, 2))))
    }

    @Test fun approvalGeometryMasksEditableAndPersonalControlsAndRejectsBadBounds() {
        val input = element("Search text").copy(editable = true, bounds = listOf(0, 100, 200, 300))
        val personal = element("private@example.org").copy(bounds = listOf(900, 900, 999, 999))
        val visible = element("Delete item").copy(bounds = listOf(350, 350, 650, 650))
        val page = screen().copy(elements = listOf(input, personal, visible))
        val rectangles = SensitiveFrameRedaction.controlRegions(page, 100, 100)!!
        assertEquals(2, rectangles.size)
        assertEquals(RedactionRect(0, 6, 25, 35), rectangles[0])
        assertEquals(100, rectangles[1].right)
        assertEquals(100, rectangles[1].bottom)
        assertNull(SensitiveFrameRedaction.controlRegions(page.copy(elements = listOf(input.copy(bounds = listOf(10, 10, 8, 9)))), 100, 100))
        assertNull(SensitiveFrameRedaction.controlRegions(page.copy(protected = true), 100, 100))
    }
}
