package com.wangzan101.mika.core.screen

/** Local structural evidence from one settled screen action. No screen text or image is carried. */
data class StateDiff(
    val beforeSig: Long,
    val afterSig: Long,
    val stateChanged: Boolean,
    val delta: PageDelta? = null,
)

data class PageDelta(
    val added: Int,
    val removed: Int,
    val moved: Int,
    val edited: Int,
    val toggled: Int,
    val focusMoved: Boolean,
)
