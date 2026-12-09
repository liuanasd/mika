package com.wangzan101.mika.capsule

import com.wangzan101.mika.core.agent.TaskState

/** Only autonomous work owns the screen. Waiting for the user must not hide their controls. */
internal fun capsuleHiddenForAutomation(globallyPaused: Boolean, states: Sequence<TaskState>): Boolean =
    !globallyPaused && states.any { it is TaskState.Running }
