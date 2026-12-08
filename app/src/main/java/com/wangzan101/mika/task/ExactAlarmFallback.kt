package com.wangzan101.mika.task

/** The system can reject an exact alarm even after the permission probe succeeds. */
internal fun armWithExactFallback(
    exactAvailable: Boolean,
    exact: () -> Unit,
    inexact: () -> Unit,
    onExactDenied: (SecurityException) -> Unit,
) {
    if (!exactAvailable) {
        inexact()
        return
    }
    try {
        exact()
    } catch (denied: SecurityException) {
        onExactDenied(denied)
        inexact()
    }
}
