package com.wangzan101.mika.cap.phone.a11y

import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.capsule.ControlBorder

/** Only the current local View can attest to its attach id and actual LayoutParams.
 * Title, package name, empty accessibility bounds and window type alone prove nothing.
 * The pixel exception is limited to Android 14+ target-window captures. */
internal object ControlBorderWindow {
    fun proof(w: AccessibilityWindowInfo): VisualWindowEvents.Border? =
        if (Build.VERSION.SDK_INT >= 34) attached(w) else null

    fun paintOnly(w: AccessibilityWindowInfo): Boolean = attached(w) != null

    private fun attached(w: AccessibilityWindowInfo): VisualWindowEvents.Border? {
        if (Build.VERSION.SDK_INT < 30 || w.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
            w.displayId != Display.DEFAULT_DISPLAY || w.id < 0 || w.isActive || w.isFocused ||
            w.isAccessibilityFocused || w.isInPictureInPictureMode || w.childCount != 0 ||
            !w.title.contentEquals(ControlBorder.TITLE)) return null
        val generation = ControlBorder.generation
        if (!ControlBorder.matchesWindow(w.id) || generation != ControlBorder.generation) return null
        return VisualWindowEvents.Border(w.id, generation)
    }
}
