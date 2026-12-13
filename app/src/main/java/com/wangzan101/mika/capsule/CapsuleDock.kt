package com.wangzan101.mika.capsule

// Value types retained for reading existing preferences. No docking window is created.
enum class DockSide { Left, Right }

/** 胶囊停在哪:[side] 贴哪一边,[fraction] 是高度在可摆范围里的比例(0 最上,1 最下),按比例记,转屏后照样摆回原处。 */
data class CapsuleDock(val side: DockSide = DockSide.Right, val fraction: Float = 0f)
