package com.wangzan101.mika.workflow.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.wangzan101.mika.workflow.WorkflowRuntime

/** Binary/source compatibility for obsolete callers. Never loads, renders or starts a local catalog. */
@Suppress("UNUSED_PARAMETER")
@Composable
internal fun WorkflowsScreen(
    runtime: WorkflowRuntime,
    onBack: () -> Unit,
    onOpenConversation: ((String) -> Unit)? = null,
    onUseResult: ((String) -> Unit)? = null,
) {
    LaunchedEffect(Unit) { onBack() }
}
