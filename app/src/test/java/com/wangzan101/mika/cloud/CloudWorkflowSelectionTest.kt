package com.wangzan101.mika.cloud

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudWorkflowSelectionTest {
    private val ids = listOf("one_from_server","another_from_server")
    private fun allowed(id: String? = ids[0], catalog: List<String> = ids, draft: String = "",
        remaining: Int = 1, accessible: Boolean = true, busy: Boolean = false, upgrade: Boolean = false) =
        cloudSubmissionReady(id, catalog, draft, remaining, accessible, busy, upgrade)

    @Test fun explicitSelectionIsRequiredEvenIfOnlyOneOptionExists() {
        assertFalse(allowed(null, listOf(ids[0])))
        assertFalse(allowed("", ids))
    }

    @Test fun obsoleteOrGuessedIdIsRejected() {
        assertFalse(allowed("unknown")); assertFalse(allowed(ids[0], listOf(ids[1])))
        assertFalse(allowed(catalog = emptyList()))
    }

    @Test fun requestBudgetIsNotSilentlyTruncated() {
        assertTrue(allowed(draft = "测".repeat(CLOUD_INPUT_LIMIT)))
        assertFalse(allowed(draft = "测".repeat(CLOUD_INPUT_LIMIT + 1)))
    }

    @Test fun accountAndRuntimeGatesStayClosed() {
        assertFalse(allowed(remaining = 0)); assertFalse(allowed(accessible = false))
        assertFalse(allowed(busy = true)); assertFalse(allowed(upgrade = true))
    }

    @Test fun selectedEntitledWorkflowCanAcceptOptionalInput() {
        assertTrue(allowed(ids[1])); assertTrue(allowed(ids[1], draft = "补充要求"))
    }
}
