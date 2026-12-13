package com.wangzan101.mika.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StableTargetRebindTest {
    private fun identity(ref: String, label: String, rowKey: String, neighbors: String) = StableTargetIdentity(
        packageName = "com.demo.app", signingDigest = "sha256:demo-signer", versionCode = 100L,
        displayId = 0, windowId = 7, taskId = "task-1", goalRevisionId = 3,
        role = "android.widget.Button", actionCapability = 16, resourceId = "",
        label = label, rowKey = rowKey, neighborSignature = neighbors, parentContainerHash = "list-root", checked = null,
    )
    private fun item(ref: String, label: String, y: Int, rowKey: String) =
        PlanControl(ref, "", label, "Button", true, false, false, "", null, false, rowKey, false, "", bounds1000 = listOf(0, y, 100, y + 10))

    @Test fun rebindsShiftedRowUniquely() {
        val planned = identity("e3", "目标行", "row-42", "prev|next")
        val liveItems = listOf(item("e9", "新插入", 100, "row-new"), item("e12", "目标行", 220, "row-42"))
        val result = rebindUniqueTarget(planned, "sha256:demo-signer", 0, 7, "task-1", 3, liveItems) { c ->
            identity(c.ref, c.text, c.path, "prev|next")
        }
        assertTrue(result is RebindResult.Matched)
        assertEquals("e12", (result as RebindResult.Matched).control.ref)
    }

    @Test fun rejectsDuplicateRowAmbiguity() {
        val planned = identity("e3", "目标行", "row-42", "prev|next")
        val liveItems = listOf(item("e9", "目标行", 100, "row-42"), item("e12", "目标行", 220, "row-42"))
        val result = rebindUniqueTarget(planned, "sha256:demo-signer", 0, 7, "task-1", 3, liveItems) { c ->
            identity(c.ref, c.text, c.path, "prev|next")
        }
        assertEquals("AMBIGUOUS_TARGET_REBIND", (result as RebindResult.Rejected).code)
    }

    @Test fun rejectsSigningDigestMismatch() {
        val planned = identity("e3", "目标行", "row-42", "prev|next")
        val result = rebindUniqueTarget(planned, "sha256:other", 0, 7, "task-1", 3, listOf(item("e12", "目标行", 220, "row-42"))) { c ->
            identity(c.ref, c.text, c.path, "prev|next")
        }
        assertEquals("APP_SIGNING_MISMATCH", (result as RebindResult.Rejected).code)
    }
}