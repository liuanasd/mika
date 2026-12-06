package com.wangzan101.mika.core.learn.memory

data class MistakeReviewInput(
    val goal: String,
    val appName: String? = null,
    val succeeded: Boolean,
    val partialOrMissed: Boolean = false,
    val finalSummary: String = "",
    val failedToolNotes: List<String> = emptyList(),
    val retriedTools: List<String> = emptyList(),
    val userSteers: List<String> = emptyList(),
    val injectedMistakeIds: List<String> = emptyList(),
)

/**
 * 任务收尾后台异步错题提炼与过时经验降权器：
 * - 完全在后台异步执行，零前台热路径阻塞；
 * - 若任务顺利完成且未发生失败/重试/纠偏，同时存在注入的旧错题，说明旧经验可能已过时（原路已跑通），自动调用 [MistakeLedgerStore.demoteOutdated] 降低其权重；
 * - 若发生失败、漏项、误点重试或用户中途纠偏，提炼 1 条精简避坑经验入库（强制经 [SensitiveFilter.sanitizeForPortraitPrompt] 与 [SensitiveFilter.hitPortrait] 脱敏）。
 */
object MistakeDistiller {
    fun reviewAndRecord(
        input: MistakeReviewInput,
        store: MistakeLedgerStore,
    ): MistakeMutationResult? {
        val hadTroubles = !input.succeeded ||
            input.partialOrMissed ||
            input.failedToolNotes.isNotEmpty() ||
            input.retriedTools.isNotEmpty() ||
            input.userSteers.isNotEmpty()

        if (!hadTroubles) {
            if (input.injectedMistakeIds.isNotEmpty()) {
                store.demoteOutdated(input.injectedMistakeIds)
            }
            return null
        }

        val scene = deriveScene(input.appName, input.goal)
        val rawMistake = when {
            input.userSteers.isNotEmpty() -> "用户纠偏：${input.userSteers.last()}"
            input.failedToolNotes.isNotEmpty() -> input.failedToolNotes.first()
            input.retriedTools.isNotEmpty() -> "重复重试未生效(${input.retriedTools.distinct().joinToString(",")})"
            input.partialOrMissed -> "遗漏目标：${input.finalSummary.ifBlank { input.goal }}"
            else -> input.finalSummary.ifBlank { "任务执行受阻未完成" }
        }
        val rawRule = when {
            input.userSteers.isNotEmpty() -> "按用户指令调整路径：${input.userSteers.last()}"
            input.partialOrMissed -> "结束前逐项核对全部页签/弹窗与遗漏条件"
            input.retriedTools.isNotEmpty() -> "连续重试无效时及时返回/搜索/换定位策略"
            input.failedToolNotes.any { it.contains("launch", ignoreCase = true) || it.contains("打开") } ->
                "核对包名或后台弹窗权限后切换启动/搜索入口"
            else -> "先读清当前界面与元素再切换备选操作路径"
        }

        val sanitizedMistake = SensitiveFilter.sanitizeForPortraitPrompt(rawMistake)
        val sanitizedRule = SensitiveFilter.sanitizeForPortraitPrompt(rawRule)
        return store.record(
            scene = SensitiveFilter.sanitizeForPortraitPrompt(scene),
            mistakeOrMiss = sanitizedMistake,
            avoidanceRule = sanitizedRule,
            pinned = false,
        )
    }

    private fun deriveScene(appName: String?, goal: String): String {
        val cleanApp = appName?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanApp != null) return cleanApp.take(MistakeLedgerStore.MAX_SCENE_CHARS)
        val cleanGoal = goal.trim().replace(Regex("[\\r\\n]+"), " ")
        return cleanGoal.take(MistakeLedgerStore.MAX_SCENE_CHARS).ifEmpty { "通用任务" }
    }
}
