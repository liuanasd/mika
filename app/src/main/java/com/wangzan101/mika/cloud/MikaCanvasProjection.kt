package com.wangzan101.mika.cloud

/** A read-only presentation over the same display-safe local transcript as before. */
internal data class CanvasTurn(val wish: String, val steps: List<PlanTimelineStep>)

internal fun PlanStatus.canvasTurns(): List<CanvasTurn> {
    val text = CloudDisplay.text(goal, "")
    // Old records lack exact turn boundaries. Never split them on arbitrary user text.
    fun original() = listOf(CanvasTurn(text.ifBlank { "未保留原始愿望" }, timeline))
    if (text.isBlank() || turnBoundaries.isEmpty()) return original()
    var offset = 0
    var index = 0
    var previous = 0
    val turns = mutableListOf<CanvasTurn>()
    for (turn in turnBoundaries) {
        val end = turn.initialLength
        if (end <= offset || !text.startsWith(DISPLAY_AMENDMENT, end) ||
            turn.afterStep < previous || end + DISPLAY_AMENDMENT.length >= text.length) return original()
        val start = index
        while (index < timeline.size && timeline[index].step <= turn.afterStep) index++
        turns += CanvasTurn(CloudDisplay.text(text.substring(offset, end), "本次要求"), timeline.subList(start, index))
        offset = end + DISPLAY_AMENDMENT.length
        previous = turn.afterStep
    }
    turns += CanvasTurn(CloudDisplay.text(text.substring(offset), "补充要求"), timeline.subList(index, timeline.size))
    return turns
}

internal fun PlanStatus.canvasTitle(): String {
    val title = CloudDisplay.text(goal, "本机任务")
    return turnBoundaries.firstOrNull()?.initialLength
        ?.takeIf { it > 0 && title.startsWith(DISPLAY_AMENDMENT, it) }
        ?.let { CloudDisplay.text(title.substring(0, it), "本机任务") } ?: title
}

internal fun PlanStatus.mayRunAgain() = !held && !running && state != "STOPPING" &&
    !unresolved && goal.isNotBlank() && !groupedFolder

/** No archived record, even one with the same task title, can grant resume. */
internal fun PlanStatus.currentCheckpoint(current: PlanStatus?): Boolean =
    current != null && taskId == current.taskId && scope == current.scope && canResume && current.canResume &&
        folderWindow == current.folderWindow

internal fun PlanStatus.elapsedLabel(now: Long): String? {
    val end = if (running || held || state == "STOPPING") now else endedAt
    if (startedAt <= 0 || end < startedAt) return null
    val elapsed = (end - startedAt) / 1000
    return when {
        elapsed >= 3600 -> "${elapsed / 3600} 小时 ${elapsed / 60 % 60} 分"
        elapsed >= 60 -> "${elapsed / 60} 分 ${elapsed % 60} 秒"
        else -> "$elapsed 秒"
    }
}

internal fun PlanTimelineStep.webLabel(): String? = when (webSearchStatus) {
    "searching" -> "联网检索"
    "fetching" -> "读取公开资料"
    "found" -> "已查到公开资料"
    "unavailable" -> "未取得公开资料"
    else -> null
}

// The wire contains a status per step, not a document count or a source URL.
internal fun List<PlanTimelineStep>.webCaption(): String {
    val lookups = count { it.webLabel() != null }
    return if (lookups > 0) " · 联网查证 $lookups 步" else ""
}

/** Project the shared transcript into the collapsible progress card; terminal auto-folds. */
internal fun PlanStatus.liveProgressUiState(expanded: Boolean): LiveProgressUiState {
    val terminal = !running && !held && state != "STOPPING" && (endedAt > 0 || state in setOf("VERIFIED_DONE", "PARTIAL_DONE", "FALSE_DONE", "FAILED", "CANCELLED", "UNKNOWN"))
    val last = timeline.lastOrNull()
    val state0 = LiveProgressUiState(
        taskId = taskId,
        planSummary = CloudDisplay.text(goal, "本机任务"),
        currentAction = last?.action?.ifBlank { last.stageLabel } ?: "",
        lastResult = last?.result ?: "",
        nextStep = if (running) "继续执行" else "",
        blocker = if (held) "等待人工处理" else null,
        isTerminal = terminal,
        expanded = expanded,
    )
    return if (terminal) state0.onTerminalReached() else state0
}
