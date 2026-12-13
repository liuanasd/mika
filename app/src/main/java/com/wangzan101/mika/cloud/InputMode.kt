package com.wangzan101.mika.cloud

internal enum class InputMode(val label: String) {
    Auto("自动"), Talk("仅对话"), Control("控手机");

    val permitsDevice get() = this != Talk
    val directDevice get() = this == Control
}

/** Opaque selection instance, not just the enum: Auto → Talk → Auto must never
 * re-authorize the stale classifier response that was pending before a switch. */
internal class InputSelection(val mode: InputMode) {
    fun canStart(selected: InputSelection) = this === selected && mode.permitsDevice
    fun allowHandoff(selected: InputSelection) = mode == InputMode.Auto && canStart(selected)
}

/** C02-2: deterministic draft cap; overlong wishes are truncated, never OOM. */
internal const val MAX_WISH_DRAFT_CHARS = 4000

/** Single shared source of truth for the wish draft and the mode selection identity.
 * Both the main canvas and the capsule input row subscribe to this coordinator. */
internal class SharedInputCoordinator(initial: InputMode = InputMode.Auto) {
    private val _selection = kotlinx.coroutines.flow.MutableStateFlow(InputSelection(initial))
    val selection: kotlinx.coroutines.flow.StateFlow<InputSelection> = _selection
    private val _draft = kotlinx.coroutines.flow.MutableStateFlow("")
    val draft: kotlinx.coroutines.flow.StateFlow<String> = _draft

    fun selectMode(mode: InputMode): InputSelection {
        val next = InputSelection(mode)
        _selection.value = next
        return next
    }

    fun updateDraft(text: String) {
        _draft.value = if (text.length > MAX_WISH_DRAFT_CHARS) text.substring(0, MAX_WISH_DRAFT_CHARS) else text
    }

    fun clearDraft() { _draft.value = "" }
}
