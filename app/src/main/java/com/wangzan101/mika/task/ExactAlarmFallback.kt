package com.wangzan101.mika.task

/** The system can reject an exact alarm even after the permission probe succeeds. */
internal fun armWithExactFallback(
    exactAvailable: Boolean,
    exact: () -> Unit,
    inexact: () -> Unit,
    onExactDenied: (SecurityException) -> Unit,
): Boolean {
    if (!exactAvailable) {
        inexact()
        return false
    }
    return try {
        exact()
        true
    } catch (denied: SecurityException) {
        onExactDenied(denied)
        inexact()
        false
    }
}
