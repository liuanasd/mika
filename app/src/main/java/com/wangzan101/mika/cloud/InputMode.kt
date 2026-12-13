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
