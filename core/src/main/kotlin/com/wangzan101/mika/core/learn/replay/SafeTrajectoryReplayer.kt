package com.wangzan101.mika.core.learn.replay

import com.wangzan101.mika.core.agent.StepMetricsRecorder
import com.wangzan101.mika.core.agent.UiSettledWaiter
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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
            val handoff: NavigationHandoff,
        ) : Outcome
        data class Diverged(
            val trajectory: DistilledTrajectory,
            val executedSteps: Int,
            val reason: String,
            val landedPackage: String?,
            val screenSummary: String,
            val handoff: NavigationHandoff,
        ) : Outcome
    }

    data class ExecutedNavigation(val action: String, val target: String?)

    data class NavigationHandoff(
        val executed: List<ExecutedNavigation>,
        val plannedSteps: Int,
        val observedPackage: String?,
        val visibleLabels: List<String>,
        val stopReason: String? = null,
    ) {
        internal fun toPromptJson(): String = buildJsonObject {
            put("status", if (stopReason == null) "navigation_completed" else "navigation_interrupted")
            put("executed_steps", executed.size)
            put("planned_steps", plannedSteps)
            put("executed_navigation", buildJsonArray {
                for ((index, step) in executed.withIndex()) add(buildJsonObject {
                    put("step", index + 1)
                    put("action", step.action)
                    step.target?.let { put("target", it) }
                })
            })
            observedPackage?.let { put("current_package", it) }
            put("visible_labels", buildJsonArray {
                for (label in visibleLabels) add(kotlinx.serialization.json.JsonPrimitive(label))
            })
            stopReason?.let {
                put("next_unfinished_step", (executed.size + 1).coerceAtMost(plannedSteps))
                put("stop_reason", it)
            }
        }.toString()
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

        val executed = mutableListOf<ExecutedNavigation>()
        val hasEntry = !traj.entryIntentUri.isNullOrBlank() || !traj.entryPackage.isNullOrBlank()
        val planned = steps.size + if (hasEntry) 1 else 0
        fun handoff(snap: ScreenSnapshot?, stopReason: String? = null) = NavigationHandoff(
            executed.toList(), planned, snap?.packageName, labels(snap), stopReason,
        )
        fun diverged(reason: String, snap: ScreenSnapshot? = null): Outcome.Diverged {
            store.recordFailure(traj.id, clock())
            return Outcome.Diverged(traj, executed.size, reason, snap?.packageName, summarize(snap), handoff(snap, reason))
        }

        // 1. 入口步：直达 Intent 或启动包名
        if (hasEntry) {
            val t0 = clock()
            val entryOk = attempt {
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
            } == true

            if (!entryOk) return diverged("entry_launch_failed")
            settledWaiter?.awaitSettled(isSettled)
            val entryAction = if (traj.entryIntentUri.isNullOrBlank()) "phone_launch_app" else "phone_open_link"
            // Do not place a saved deep link's query or path in the handoff.
            executed += ExecutedNavigation(entryAction, traj.entryPackage)
            metrics?.recordReplayStep(goal, (clock() - t0).coerceAtLeast(0L))
        }

        // 2. 逐步锚点校验 + 本地执行
        for ((index, step) in steps.withIndex()) {
            val tStep = clock()
            val snap = attempt { port.snapshot() }
            if (snap == null || snap.protected) {
                return diverged("screen_unavailable_or_protected_at_step_${index + 1}", snap)
            }
            if (step.expectedPackage != null && snap.packageName != step.expectedPackage) {
                return diverged("package_mismatch_expected_${step.expectedPackage}_got_${snap.packageName}", snap)
            }

            var target = step.expectedPackage
            val stepOk = when (step.tool) {
                "phone_tap" -> {
                    val matched = matchUniqueAnchor(snap, step) ?: return diverged("anchor_mismatch_at_step_${index + 1}", snap)
                    target = (matched.resourceId ?: matched.name).trim().take(100)
                    attempt { port.tapElement(matched.ref, snap.snapshotId) } == true
                }
                "phone_back", "phone_press_key" -> {
                    attempt { port.back() } == true
                }
                "phone_launch_app" -> {
                    val pkg = step.expectedPackage ?: traj.entryPackage
                    target = pkg
                    !pkg.isNullOrBlank() && attempt { port.launchPackage(pkg) } == true
                }
                else -> false
            }

            if (!stepOk) return diverged("action_execution_failed_at_step_${index + 1}", attempt { port.snapshot() })

            settledWaiter?.awaitSettled(isSettled)
            executed += ExecutedNavigation(step.tool, target)
            metrics?.recordReplayStep(goal, (clock() - tStep).coerceAtLeast(0L))
        }

        val finalSnap = attempt { port.snapshot() }
        store.recordSuccess(traj.id, clock())
        return Outcome.Completed(
            trajectory = traj,
            executedSteps = executed.size,
            landedPackage = finalSnap?.packageName ?: traj.entryPackage,
            screenSummary = summarize(finalSnap),
            handoff = handoff(finalSnap),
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

    private inline fun <T> attempt(action: () -> T): T? = try {
        action()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun labels(snap: ScreenSnapshot?): List<String> = snap?.takeUnless { it.protected }?.elements.orEmpty()
        .asSequence().filterNot { it.secret || it.editable }.map { it.name.trim().take(60) }
        .filter { it.isNotEmpty() }.distinct().take(8).toList()

    private fun summarize(snap: ScreenSnapshot?): String {
        if (snap == null) return ""
        val pkg = snap.packageName ?: "unknown"
        return "$pkg: ${labels(snap).joinToString(", ")}"
    }
}
