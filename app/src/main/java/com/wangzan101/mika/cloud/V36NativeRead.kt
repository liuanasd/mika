package com.wangzan101.mika.cloud

import com.wangzan101.mika.cap.phone.a11y.VisualWindowEvents

/** No geometry exemption: only a complete, live, independently authenticated chrome journal. */
internal object V36NativeRead {
    fun passive(items: List<PlanControl>) = items.isNotEmpty() && items.all {
        it.text.isNotBlank() && !it.clickable && !it.editable && !it.scrollable && !it.protectedParent &&
            it.checked == null && it.bounds1000.isEmpty() && it.glyph == null && it.actionLabel.isEmpty()
    }

    fun matches(verdict: VisualWindowEvents.Check, focus: Int, initial: VisualWindowEvents.Box,
                current: VisualWindowEvents.Box, start: Long?, end: Long, latest: Long) =
        verdict == VisualWindowEvents.Check.MASKED_CHROME && focus == 3 &&
            initial.left < initial.right && initial.top < initial.bottom && initial == current &&
            start != null && start >= 0 && end > start && end == latest
}
