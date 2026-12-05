package com.wangzan101.mika.core.model

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Coroutine-scoped per-call options passed down through [ChatModel] and [StreamingChatModel]
 * wrappers without altering their interface signatures.
 *
 * - [reasoningEffort]: optional per-call reasoning effort override (`"none"`, `"low"`, etc.).
 * - [autoReasoningEffort]: true when [reasoningEffort] was chosen automatically rather than
 *   explicitly requested by the user, allowing adapters to drop/adapt if an upstream rejects it.
 * - [maxTokens]: optional per-call output token ceiling override.
 * - [onThinking]: incremental full-text thinking callback invoked during SSE streaming.
 */
data class ModelCallHint(
    val reasoningEffort: String? = null,
    val autoReasoningEffort: Boolean = false,
    val maxTokens: Int? = null,
    val onThinking: ((String) -> Unit)? = null,
) : AbstractCoroutineContextElement(ModelCallHint) {
    companion object Key : CoroutineContext.Key<ModelCallHint>
}
