package com.wangzan101.mika.cloud

import com.wangzan101.mika.core.cloud.CloudActiveTask
import com.wangzan101.mika.core.cloud.CloudDevice

/**
 * The residual card has cancellation authority only. Even NOT_ISSUED describes
 * the current pending ticket, not earlier steps. Neither the task projection nor
 * a FREE read-back binds a prior wish to a checkpoint with no previous writes.
 * Never retain the wish or hand this callback a task launcher.
 */
internal suspend fun stopResidualFromDashboard(
    holder: CloudActiveTask,
    account: CloudDevice?,
    stop: suspend (String, CloudDevice?) -> String?,
    errorText: (String) -> String,
): String {
    if (account?.activeTask != holder || account.lockState != "BUSY" ||
        (account.lockEpoch ?: 0L) !in 1 until Long.MAX_VALUE)
        return errorText("RESIDUAL_END_UNCONFIRMED")
    val error = stop(holder.taskId, account)
    return if (error == null) "已结束云端残留任务，未自动重试。请先核实手机上的操作结果，必要时再手动发送。"
    else errorText(error)
}
