package com.wangzan101.mika.supervise

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.agent.FailKind
import com.wangzan101.mika.core.agent.RunProgress
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.core.remote.RemoteStatus
import com.wangzan101.mika.core.remote.RemoteTask
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.supervise.SupervisedEvidence
import com.wangzan101.mika.core.supervise.SupervisedTaskSnapshot
import com.wangzan101.mika.core.supervise.SupervisionPort
import com.wangzan101.mika.core.supervise.SupervisionWakePolicy
import com.wangzan101.mika.core.supervise.WakeReason
import com.wangzan101.mika.task.TaskRun

/**
 * 手机本地任务与远程任务统一的单任务监督适配器：
 * - 只按被授权的那一个 `taskId` 查询，不枚举整机对话、历史或未授权任务；
 * - 注入指导走 `TaskRun.steerSupervised`，只在当前运行任务有效时写入，绝不重开新任务。
 */
class AndroidSupervisionPort(
    private val runs: () -> List<TaskRun>,
    private val remoteTask: (String) -> RemoteTask?,
    private val conversationExists: (String) -> Boolean,
    private val latestTurn: (String) -> Turn?,
) : SupervisionPort {

    constructor(app: MikaApp) : this(
        runs = { app.taskState.runs.value },
        remoteTask = { id -> app.remoteTasks.get(id) },
        conversationExists = { id -> app.conversations.exists(id) },
        latestTurn = { id -> app.conversations.turns(id).lastOrNull() },
    )

    override fun snapshot(taskId: String): SupervisedTaskSnapshot? {
        val clean = taskId.trim()
        if (clean.isEmpty()) return null
        runs().firstOrNull { it.conversationId == clean || it.mcpExternalId == clean }?.let { run ->
            return fromLiveState(
                taskId = clean,
                goal = run.goal,
                state = run.state.value,
                activities = run.activities.value,
                runId = run.runId.value,
                conversationId = run.conversationId,
            )
        }
        remoteTask(clean)?.let { rt -> return fromRemoteTask(rt) }
        if (conversationExists(clean)) {
            latestTurn(clean)?.let { turn -> return fromTurn(clean, turn) }
        }
        return null
    }

    override fun steerSupervised(taskId: String, messageId: String, prompt: String): Boolean {
        val clean = taskId.trim()
        if (clean.isEmpty()) return false
        val run = runs().firstOrNull { it.conversationId == clean || it.mcpExternalId == clean } ?: return false
        return run.steerSupervised(prompt, messageId)
    }

    companion object {
        internal fun fromLiveState(
            taskId: String,
            goal: String,
            state: TaskState,
            activities: List<RunEvent.Activity>,
            runId: String? = null,
            conversationId: String? = null,
        ): SupervisedTaskSnapshot {
            val status = RemoteStatus.of(state)
            val currentStep = (state as? TaskState.Running)?.step ?: activities.size
            val recentFailures = activities.takeLast(5).count { it.failed }
            val (wakeReason, wakeDetail) = SupervisionWakePolicy.evaluate(state, recentFailures)
            val activityText = when (state) {
                is TaskState.Running -> state.narration ?: state.reason ?: state.note
                is TaskState.Held -> state.reason.why.ifBlank { state.reason.code }
                is TaskState.WaitingInput -> "等待机主或监督回答：${state.prompt}"
                is TaskState.WaitingConfirmation -> state.request.hardPending?.let { "敏感操作已挂起：${it.reason.name}" }
                    ?: "等待机主在手机确认：${state.request.app}"
                is TaskState.WaitingTakeover -> "等待机主在手机接管：${state.message.ifBlank { state.reason }}"
                is TaskState.Succeeded -> state.answer
                is TaskState.Failed -> state.reason
                TaskState.Cancelled -> "已中止"
                TaskState.Idle -> "准备中"
            }

            val completed = buildList {
                val runningProgress = (state as? TaskState.Running)?.progress as? RunProgress.Task
                runningProgress?.goals?.let { g ->
                    g.items.forEachIndexed { idx, label ->
                        if ((idx + 1) in g.confirmed) add(label)
                    }
                }
                if (isEmpty()) {
                    activities.filter { !it.failed }.takeLast(12).forEach { act ->
                        add(listOfNotNull(act.label, act.target?.takeIf { it.isNotBlank() }, act.title?.takeIf { it.isNotBlank() }).joinToString(" · "))
                    }
                }
            }

            val blockers = buildList {
                when (state) {
                    is TaskState.Held -> add(state.reason.why.ifBlank { state.reason.code })
                    is TaskState.WaitingInput -> add(state.prompt)
                    is TaskState.WaitingConfirmation -> add(state.request.hardPending?.let { "等待机主处理：${it.reason.name}" }
                        ?: "需机主在手机审批：${state.request.app}")
                    is TaskState.WaitingTakeover -> add(state.message.ifBlank { state.reason })
                    is TaskState.Failed -> add(state.reason)
                    else -> Unit
                }
                activities.filter { it.failed }.takeLast(3).forEach { act ->
                    val detail = act.effect?.takeIf { it.isNotBlank() } ?: act.target?.takeIf { it.isNotBlank() }
                    add("失败动作 ${act.label}${detail?.let { ": $it" }.orEmpty()}")
                }
            }.distinct()

            val evidence = buildList {
                activities.takeLast(15).forEach { act ->
                    val summary = listOfNotNull(act.target?.takeIf { it.isNotBlank() }, act.title?.takeIf { it.isNotBlank() }, act.effect?.takeIf { it.isNotBlank() }).joinToString(" · ").ifEmpty { act.label }
                    add(
                        SupervisedEvidence(
                            kind = if (act.failed) "activity_failed" else "activity_ok",
                            step = act.step,
                            label = act.label,
                            summary = summary,
                            atMs = act.atMs,
                        ),
                    )
                }
                if (state is TaskState.Succeeded && state.answer.isNotBlank()) {
                    add(
                        SupervisedEvidence(
                            kind = "final_answer",
                            step = currentStep,
                            label = if (state.verified) "已核验结果" else "结果汇报",
                            summary = state.answer,
                            atMs = System.currentTimeMillis(),
                        ),
                    )
                }
            }

            val needsApproval = state is TaskState.WaitingConfirmation ||
                state is TaskState.WaitingTakeover ||
                state is TaskState.WaitingInput ||
                (state as? TaskState.Held)?.reason?.needsYou == true

            return SupervisedTaskSnapshot(
                taskId = taskId,
                goal = goal,
                status = status,
                currentStep = currentStep,
                currentActivity = activityText,
                completedItems = completed,
                blockers = blockers,
                evidence = evidence,
                wakeReason = wakeReason,
                wakeDetail = wakeDetail,
                needsPhoneApproval = needsApproval,
                runId = runId,
                conversationId = conversationId,
            )
        }

        internal fun fromRemoteTask(task: RemoteTask): SupervisedTaskSnapshot {
            val state = task.state
            if (state != null) {
                return fromLiveState(task.id, task.goal, state, emptyList(), runId = task.runId, conversationId = task.conversation)
            }
            return SupervisedTaskSnapshot(
                taskId = task.id,
                goal = task.goal,
                status = RemoteStatus.of(null),
                currentStep = 0,
                currentActivity = "准备中",
                completedItems = emptyList(),
                blockers = emptyList(),
                evidence = emptyList(),
                wakeReason = WakeReason.NONE,
                wakeDetail = null,
                needsPhoneApproval = false,
                runId = task.runId,
                conversationId = task.conversation,
            )
        }

        internal fun fromTurn(taskId: String, turn: Turn): SupervisedTaskSnapshot {
            val st = when (turn.status) {
                "succeeded" -> TaskState.Succeeded(turn.outcome, verified = true, note = turn.note)
                "cancelled" -> TaskState.Cancelled
                "failed" -> TaskState.Failed(turn.note ?: turn.outcome, FailKind.GaveUp)
                else -> TaskState.Succeeded(turn.outcome, note = turn.note)
            }
            val evidence = buildList {
                turn.toolCalls.takeLast(12).forEach { call ->
                    add(
                        SupervisedEvidence(
                            kind = if (call.failed) "tool_failed" else "tool_ok",
                            step = null,
                            label = call.label,
                            summary = "${call.label} (${call.durationMs}ms)",
                            atMs = turn.atMs ?: 0L,
                        ),
                    )
                }
                if (turn.outcome.isNotBlank()) {
                    add(
                        SupervisedEvidence(
                            kind = "final_answer",
                            step = turn.toolCalls.size,
                            label = "最终汇报",
                            summary = turn.outcome,
                            atMs = turn.atMs ?: 0L,
                        ),
                    )
                }
            }
            val (wakeReason, wakeDetail) = SupervisionWakePolicy.evaluate(st, 0)
            return SupervisedTaskSnapshot(
                taskId = taskId,
                goal = turn.userText,
                status = RemoteStatus.of(st),
                currentStep = turn.toolCalls.size,
                currentActivity = turn.outcome.ifBlank { turn.note },
                completedItems = turn.toolCalls.filter { !it.failed }.map { it.label },
                blockers = if (turn.status == "failed") listOfNotNull(turn.note ?: turn.outcome.takeIf { it.isNotBlank() }) else emptyList(),
                evidence = evidence,
                wakeReason = wakeReason,
                wakeDetail = wakeDetail,
                needsPhoneApproval = false,
            )
        }
    }
}
