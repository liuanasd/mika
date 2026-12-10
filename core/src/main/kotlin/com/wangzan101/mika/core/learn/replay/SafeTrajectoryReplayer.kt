package com.wangzan101.mika.core.learn.replay

import com.wangzan101.mika.core.agent.StepMetricsRecorder
import com.wangzan101.mika.core.agent.UiSettledWaiter
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement

/**
 * 0-LLM 锚点回放执行器（带强熔断回退）：
 * - 仅执行 `replay_policy == safe_static` 的高置信度轨迹；
 * - 每步结合 `UiSettledWaiter` 等待界面稳定，并逐项校验前台包名与唯一控件锚点（resourceId/text/contentDesc）；
 * - 任一步锚点失配、包名偏离或超时，立刻中止回放、`fail_count++` 并返回 `Diverged` 无缝交回 LLM 接管。
 */
object SafeTrajectoryReplayer {

    interface ReplayPort {
        suspend fun openIntent(action: String?, uri: String?, packageName: String?): Boolean
        suspend fun launchPackage(packageName: String): Boolean
        suspend fun snapshot(): ScreenSnapshot?
        suspend fun tapElement(ref: String, snapshotId: String): Boolean
        suspend fun back(): Boolean
    }

    sealed interface Outcome {
        data object NotMatched : Outcome
        data class RefusedUnsafe(val trajectory: DistilledTrajectory, val reason: String) : Outcome
        data class Completed(
            val trajectory: DistilledTrajectory,
            val executedSteps: Int,
            val landedPackage: String?,
            val screenSummary: String,
        ) : Outcome
        data class Diverged(
            val trajectory: DistilledTrajectory,
            val executedSteps: Int,
            val reason: String,
            val landedPackage: String?,
            val screenSummary: String,
        ) : Outcome
    }

    suspend fun replay(
        goal: String,
        store: DistilledTrajectoryStore,
        port: ReplayPort,
        settledWaiter: UiSettledWaiter? = null,
        isSettled: () -> Boolean = { true },
        metrics: StepMetricsRecorder? = null,
        clock: () -> Long = System::currentTimeMillis,
    ): Outcome {
        val normalized = SafeTrajectoryDistiller.normalizeIntent(goal)
        val traj = store.findBestMatch(normalized) ?: return Outcome.NotMatched

        // 二次安全硬校验：严禁回放 non_replayable 或含高危/动态动作的轨迹
        if (traj.replayPolicy != ReplayPolicy.SAFE_STATIC.wire) {
            return Outcome.RefusedUnsafe(traj, "policy_is_${traj.replayPolicy}")
        }
        val steps = traj.steps()
        for (st in steps) {
            if (!SafeTrajectoryDistiller.isSafeStaticStep(st)) {
                return Outcome.RefusedUnsafe(traj, "unsafe_step_${st.tool}")
            }
        }

        var executed = 0

        // 1. 入口步：直达 Intent 或启动包名
        if (!traj.entryIntentUri.isNullOrBlank() || !traj.entryPackage.isNullOrBlank()) {
            val t0 = clock()
            val entryOk = runCatching {
                val entryUri = traj.entryIntentUri
                if (!entryUri.isNullOrBlank()) {
                    if (entryUri.startsWith("action:")) {
                        port.openIntent(entryUri.removePrefix("action:"), null, null)
                    } else {
                        port.openIntent(null, entryUri, traj.entryPackage)
                    }
                } else {
                    port.launchPackage(traj.entryPackage!!)
                }
            }.getOrDefault(false)

            if (!entryOk) {
                store.recordFailure(traj.id, clock())
                return Outcome.Diverged(traj, executed, "entry_launch_failed", null, "")
            }
            settledWaiter?.awaitSettled(isSettled)
            executed++
            metrics?.recordReplayStep(goal, (clock() - t0).coerceAtLeast(0L))
        }

        // 2. 逐步锚点校验 + 本地执行
        for ((index, step) in steps.withIndex()) {
            val tStep = clock()
            val snap = runCatching { port.snapshot() }.getOrNull()
            if (snap == null || snap.protected) {
                store.recordFailure(traj.id, clock())
                return Outcome.Diverged(traj, executed, "screen_unavailable_or_protected_at_step_${index + 1}", snap?.packageName, summarize(snap))
            }
            if (step.expectedPackage != null && snap.packageName != null && snap.packageName != step.expectedPackage) {
                store.recordFailure(traj.id, clock())
                return Outcome.Diverged(
                    traj,
                    executed,
                    "package_mismatch_expected_${step.expectedPackage}_got_${snap.packageName}",
                    snap.packageName,
                    summarize(snap),
                )
            }

            val stepOk = when (step.tool) {
                "phone_tap" -> {
                    val matched = matchUniqueAnchor(snap, step)
                    if (matched == null) {
                        store.recordFailure(traj.id, clock())
                        return Outcome.Diverged(
                            traj,
                            executed,
                            "anchor_mismatch_at_step_${index + 1}:${step.resourceId ?: step.text ?: step.contentDesc}",
                            snap.packageName,
                            summarize(snap),
                        )
                    }
                    runCatching { port.tapElement(matched.ref, snap.snapshotId) }.getOrDefault(false)
                }
                "phone_back", "phone_press_key" -> {
                    runCatching { port.back() }.getOrDefault(false)
                }
                "phone_launch_app" -> {
                    val pkg = step.expectedPackage ?: traj.entryPackage
                    if (pkg.isNullOrBlank()) false else runCatching { port.launchPackage(pkg) }.getOrDefault(false)
                }
                else -> false
            }

            if (!stepOk) {
                store.recordFailure(traj.id, clock())
                return Outcome.Diverged(traj, executed, "action_execution_failed_at_step_${index + 1}", snap.packageName, summarize(snap))
            }

            settledWaiter?.awaitSettled(isSettled)
            executed++
            metrics?.recordReplayStep(goal, (clock() - tStep).coerceAtLeast(0L))
        }

        val finalSnap = runCatching { port.snapshot() }.getOrNull()
        store.recordSuccess(traj.id, clock())
        return Outcome.Completed(
            trajectory = traj,
            executedSteps = executed,
            landedPackage = finalSnap?.packageName ?: traj.entryPackage,
            screenSummary = summarize(finalSnap),
        )
    }

    /** 唯一锚点匹配：按 resourceId / text / contentDesc 精确唯一匹配，不唯一或缺失立即返回 null 触发熔断。 */
    internal fun matchUniqueAnchor(snap: ScreenSnapshot, step: DistilledStep): UiElement? {
        val id = step.resourceId?.trim()?.ifEmpty { null }
        val text = step.text?.trim()?.ifEmpty { null }
        val desc = step.contentDesc?.trim()?.ifEmpty { null }

        val candidates = snap.elements.filter { el ->
            val idOk = id == null || el.resourceId == id
            val textOk = text == null || el.name.trim() == text
            val descOk = desc == null || el.name.trim() == desc
            idOk && textOk && descOk
        }
        if (candidates.size == 1) return candidates.single()

        // 次级精确匹配：若同时带 id 和 text，当 id 改变时尝试唯一文本匹配（仅限精确全文）
        if (candidates.isEmpty() && id != null && text != null) {
            val byText = snap.elements.filter { it.name.trim() == text }
            if (byText.size == 1) return byText.single()
        }
        return null
    }

    private fun summarize(snap: ScreenSnapshot?): String {
        if (snap == null) return ""
        val pkg = snap.packageName ?: "unknown"
        val labels = snap.elements.map { it.name.trim() }.filter { it.isNotEmpty() }.distinct().take(10).joinToString(", ")
        return "$pkg: $labels"
    }
}
