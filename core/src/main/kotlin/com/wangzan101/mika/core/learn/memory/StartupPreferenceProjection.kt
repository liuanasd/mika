package com.wangzan101.mika.core.learn.memory

/**
 * The editable memory store is authoritative. Only active, user-sourced, nonsensitive preferences
 * are eligible for the task cache. A preference learned from a conversation stays scoped to it.
 */
object StartupPreferenceProjection {
    fun select(items: List<MemoryItem>, conversationId: String): List<MemoryItem> = items.asSequence()
        .filter { it.kind == MemoryKind.preference && it.status == MemoryStatus.active }
        .filter {
            when (it.source.type) {
                "manual" -> it.source.conversationId == null || it.source.conversationId == conversationId
                "user_said" -> it.source.conversationId == conversationId
                else -> false
            }
        }
        .filter { it.content.isNotBlank() && SensitiveFilter.hitPortrait(it.content) == null }
        .sortedWith(compareByDescending<MemoryItem> { it.pinned }.thenByDescending { it.updatedAt }.thenBy { it.id })
        .take(MAX_ITEMS)
        .toList()

    const val MAX_ITEMS = 16
}
