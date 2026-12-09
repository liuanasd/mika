package com.wangzan101.mika.core.screen.uistate

/** Stable per-process tree key: ignore ephemeral refs, but retain screen/app/window and element state. */
internal fun ScreenSnapshot.fuseSignature(): Long? {
    if (packageName == null || !hasWindow || protected || changedDuringRead || unreadableApp != null ||
        opened != null || captureError != null || web != null || width <= 0 || height <= 0 ||
        elements.none(UiElement::meaningful)
    ) return null
    var hash = 0L
    fun add(value: Any?) { hash = hash * 1_000_003 + (value?.hashCode() ?: 0) }
    add(packageName)
    add(width)
    add(height)
    windows.forEach { w ->
        add(w.id); add(w.type); add(w.layer); add(w.packageName); add(w.active); add(w.focused)
    }
    add(windows.size)
    elements.forEach { e ->
        // Even though the key never leaves the process, don't fold any secret field value into it.
        add(e.copy(ref = "", name = if (e.secret) "" else e.name, placeholder = e.placeholder.takeUnless { e.secret }))
    }
    add(elements.size)
    return hash
}
