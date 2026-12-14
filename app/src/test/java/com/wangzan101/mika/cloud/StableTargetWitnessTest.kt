package com.wangzan101.mika.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StableTargetWitnessTest {
    private val button = PlanControl("e1", "id/go", "查看", "Button", true, false, false,
        "", null, false, "r/0/1/1", false, "查看")
    private val planned = StableTargetIdentity("pkg", "cert", 12L, 0, 7, "task", 2, "Button", 16,
        button.resource, button.text, "row", "title", "parent", null)

    @Test fun rejectsChangedVersionOrCapabilityEvenWhenTheOuterScopeMatches() {
        for (changed in listOf(planned.copy(versionCode = 13L), planned.copy(actionCapability = 0),
            planned.copy(goalRevisionId = 3), planned.copy(taskId = "other"), planned.copy(signingDigest = "other"))) {
            assertTrue(rebindUniqueTarget(planned, "cert", 0, 7, "task", 2, listOf(button)) { changed } is RebindResult.Rejected)
        }
    }

    @Test fun neverRebindsToAnEditableControlEvenWithTheSameLabel() {
        val changed = button.copy(editable = true)
        assertTrue(rebindUniqueTarget(planned, "cert", 0, 7, "task", 2, listOf(changed)) { planned } is RebindResult.Rejected)
    }

    private val scope = NativeTapWitness.Scope("pkg", "cert", 12L, 0, 7, "task", 2)
    private fun list(vararg titles: String): List<PlanControl> {
        // Native priority ordering puts all buttons before all passive titles.
        val actions = titles.indices.map { i -> button.copy(ref = "e${i + 1}", path = "r/0/$i/1") }
        val labels = titles.mapIndexed { i, text ->
            button.copy(ref = "e${i + 1 + titles.size}", path = "r/0/$i/0", role = "TextView",
                resource = "id/name", text = text, clickable = false, actionLabel = "")
        }
        return actions + labels
    }

    private fun witness(items: List<PlanControl>, complete: Boolean = true, observed: NativeTapWitness.Scope = scope) =
        NativeTapWitness.capture(observed, items, items.associate {
            it.path to NativeTapWitness.Root(it.path.substringBeforeLast('/'), "List", "id/feed")
        }, complete)

    @Test fun bindsFreshActionAndEntryDespiteNeighboringIdenticalButtonsAndAnInsertedRow() {
        val old = list("A", "B", "C", "D")
        val live = list("new", "A", "B", "C", "D")
        val fresh = requireNotNull(witness(old)).rebind("e3", requireNotNull(witness(live)))
        // e3 still exists, with identical button text and neighbors, but now belongs to B.
        assertSame(live[3], fresh)
        assertEquals("e4", fresh?.ref)
        assertEquals("r/0/3/1", fresh?.path)
    }

    @Test fun newRefMayNotExistInOldFrameAndTheHandoffUsesTheNewControl() {
        val old = list("A", "B")
        val live = list("new1", "new2", "new3", "A", "B")
        val fresh = requireNotNull(witness(old)).rebind("e2", requireNotNull(witness(live)))
        assertSame(live[4], fresh)
        assertTrue(old.none { it.ref == fresh?.ref })
        assertEquals("查看", fresh?.text)
    }

    @Test fun refuseDuplicatesOnEitherSideEvenWhenTheOldOrdinalWouldStillMatch() {
        val original = list("A", "B", "C", "D")
        val ambiguous = list("A", "B", "C", "C", "D")
        val planned = requireNotNull(witness(original))
        val live = requireNotNull(witness(ambiguous))
        assertNull(planned.rebind("e3", live))
        assertNull(live.rebind("e3", planned))
    }

    @Test fun newRowAtTheSameOrdinalMustNotReceiveTheClick() {
        val original = list("A", "B", "C", "D")
        val replacement = list("A", "B", "new", "D")
        assertNull(requireNotNull(witness(original)).rebind("e3", requireNotNull(witness(replacement))))
    }

    @Test fun rejectTruncatedProjectionMissingRowContextAndProtectedPeers() {
        val data = list("A", "B")
        assertNull(witness(data, complete = false))
        val missing = requireNotNull(witness(data.filter { it.clickable }))
        assertNull(missing.rebind("e1", missing))
        val unsafe = data.map { if (!it.clickable) it.copy(protectedParent = true) else it }
        val protected = requireNotNull(witness(unsafe))
        assertNull(protected.rebind("e1", protected))
        assertNull(NativeTapWitness.capture(scope, data, emptyMap(), true))
    }

    @Test fun scopeComesFromEachReadNotTheCurrentPermissionRevisionOrFrameId() {
        val data = list("A", "B")
        val original = requireNotNull(witness(data))
        for (changed in listOf(scope.copy(task = "next"), scope.copy(revision = 3), scope.copy(window = 8),
            scope.copy(display = 1), scope.copy(versionCode = 13L), scope.copy(signer = "other"),
            scope.copy(packageName = "other"))) {
            val live = requireNotNull(witness(data, observed = changed))
            assertNull(original.rebind("e2", live))
        }
    }

    @Test fun sameWindowWithAReplacementContainerCannotStealARebind() {
        val items = list("A", "B")
        val changed = NativeTapWitness.capture(scope, items, items.associate {
            it.path to NativeTapWitness.Root(it.path.substringBeforeLast('/'), "List", "id/other")
        }, true)
        assertNull(requireNotNull(witness(items)).rebind("e2", requireNotNull(changed)))
    }

    @Test fun actionLabelAndOwnerSurfaceAlsoBelongToTheRow() {
        val original = list("A", "B")
        val planned = requireNotNull(witness(original))
        for (changed in listOf(original[1].copy(actionLabel = "different"), original[1].copy(surface = "row_action"))) {
            val live = original.toMutableList().apply { set(1, changed) }
            assertNull(planned.rebind("e2", requireNotNull(witness(live))))
        }
    }
}
