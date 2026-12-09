package com.wangzan101.mika.supervise

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ModelRole
import com.wangzan101.mika.core.remote.RemoteCompanion
import com.wangzan101.mika.core.supervise.ControlActionResult
import com.wangzan101.mika.core.supervise.ControlConversationDetail
import com.wangzan101.mika.core.supervise.ControlConversationSummary
import com.wangzan101.mika.core.supervise.ControlModelOption
import com.wangzan101.mika.core.supervise.ControlStartResult
import com.wangzan101.mika.core.supervise.ControlToolOption
import com.wangzan101.mika.core.supervise.ControlTurnView
import com.wangzan101.mika.core.supervise.RemoteControlPort
import com.wangzan101.mika.core.supervise.SupervisedTaskSnapshot
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.MikaPause
import com.wangzan101.mika.settings.ModelChoice
import com.wangzan101.mika.settings.SelfConfigImpl
import com.wangzan101.mika.task.MikaPauseControl
import com.wangzan101.mika.task.TaskRun
import com.wangzan101.mika.task.TaskService
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * 远程 AI 完整控制适配器：直接复用手机原生任务引擎、对话存储、模型配置、暂停与自配置端口，
 * 不另建影子任务状态，不暴露 API Key、Android Root 或跳过付款/删除确认。
 */
class AndroidRemoteControlPort(
    private val app: MikaApp,
    private val supervision: AndroidSupervisionPort = app.supervisionPort,
) : RemoteControlPort {

    private val selfConfig by lazy { SelfConfigImpl(FeatureFlags.get(app), app.customPrompt) }

    override fun phoneOnline(): Boolean = true

    override fun globalPaused(): Boolean = MikaPause.get(app).paused()

    override fun setGlobalPaused(paused: Boolean): ControlActionResult {
        val ctrl = MikaPauseControl.create(app)
        return if (paused) {
            val res = runBlocking { ctrl.pause() }
            if (res != null) ControlActionResult.Ok("已执行全局安全暂停")
            else ControlActionResult.Rejected("pause_failed", "写入暂停状态失败", 500)
        } else {
            val res = runBlocking { ctrl.resume() }
            if (res != null) ControlActionResult.Ok("已恢复全局运行")
            else ControlActionResult.Rejected("resume_failed", "写入恢复状态失败", 500)
        }
    }

    override fun models(): List<ControlModelOption> {
        val configs = app.providers.configs.value
        val roles = app.providers.roles.value
        val providers = app.providers.providers.value
        val out = LinkedHashMap<String, ControlModelOption>()
        configs.forEach { cfg ->
            out[cfg.id] = ControlModelOption(
                configId = cfg.id,
                providerId = cfg.providerId,
                providerName = cfg.name,
                model = cfg.model,
                supportsTools = cfg.capabilities.toolCalls,
                supportsVision = cfg.capabilities.vision,
                isDefaultMain = cfg.id == roles.main,
            )
        }
        providers.forEach { p ->
            p.models.orEmpty().take(24).forEach { lm ->
                val exists = configs.any { it.providerId == p.id && it.model == lm.id }
                if (!exists) {
                    val key = "${PROVIDER_PREFIX}${p.id}:${lm.id}"
                    out[key] = ControlModelOption(
                        configId = key,
                        providerId = p.id,
                        providerName = p.name,
                        model = lm.id,
                        supportsTools = lm.toolCalls ?: true,
                        supportsVision = lm.vision ?: false,
                        isDefaultMain = false,
                    )
                }
            }
        }
        return out.values.toList()
    }

    override fun switchModel(configId: String, conversationId: String?): ControlActionResult {
        val resolvedConfigId = resolveOrActivateConfig(configId)
            ?: return ControlActionResult.Rejected("model_not_found", "未找到已配置的模型: $configId", 404)
        val cfg = app.providers.configs.value.firstOrNull { it.id == resolvedConfigId }
            ?: return ControlActionResult.Rejected("model_not_found", "模型配置不可用: $resolvedConfigId", 404)
        if (!conversationId.isNullOrBlank()) {
            val current = app.conversations.settings(conversationId)
            val ok = app.conversations.setSettings(conversationId, current.copy(main = ModelChoice.Model(cfg.id)))
            if (!ok) return ControlActionResult.Rejected("switch_failed", "无法为对话设置模型", 409)
            return ControlActionResult.Ok("已为对话切换模型为 ${cfg.name} / ${cfg.model}")
        }
        val ok = app.providers.use(ModelRole.Main, cfg.providerId, cfg.model, cfg.capabilities)
        if (!ok) return ControlActionResult.Rejected("switch_failed", "切换默认主模型失败", 409)
        return ControlActionResult.Ok("已将默认主模型切换为 ${cfg.name} / ${cfg.model}")
    }

    private fun resolveOrActivateConfig(rawId: String): String? {
        app.providers.configs.value.firstOrNull { it.id == rawId }?.let { return it.id }
        if (rawId.startsWith(PROVIDER_PREFIX)) {
            val rest = rawId.removePrefix(PROVIDER_PREFIX)
            val idx = rest.indexOf(':')
            if (idx > 0 && idx < rest.length - 1) {
                val pId = rest.substring(0, idx)
                val mId = rest.substring(idx + 1)
                val provider = app.providers.provider(pId) ?: return null
                val listed = provider.models.orEmpty().firstOrNull { it.id == mId }
                val caps = Capabilities(
                    toolCalls = listed?.toolCalls ?: true,
                    vision = listed?.vision ?: false,
                    contextTokens = listed?.contextTokens ?: 64_000,
                    reasoning = listed?.reasoning ?: false,
                )
                if (app.providers.use(ModelRole.Main, provider.id, mId, caps)) {
                    return app.providers.configs.value.firstOrNull { it.providerId == provider.id && it.model == mId }?.id
                }
            }
        }
        return null
    }

    override fun conversations(limit: Int): List<ControlConversationSummary> {
        val runsByConv = app.taskState.runs.value.associateBy { it.conversationId }
        return app.conversations.listForConsole(limit).map { c ->
            val modelChoice = app.conversations.runMainChoice(c.id) as? ModelChoice.Model
            val active = runsByConv[c.id]?.let { AndroidSupervisionPort.fromLiveState(c.id, it.goal, it.state.value, it.activities.value, it.runId.value, c.id).status }
            ControlConversationSummary(
                conversationId = c.id,
                title = c.title,
                updatedAtMs = c.updatedAt,
                turnCount = c.turnCount,
                modelConfigId = modelChoice?.configId,
                activeTaskStatus = active,
            )
        }
    }

    override fun conversationDetail(conversationId: String, from: Int, limit: Int): ControlConversationDetail? {
        if (!app.conversations.exists(conversationId)) return null
        val page = app.remoteCompanion.conversation(conversationId, from, limit.coerceIn(1, RemoteCompanion.MAX_PAGE))
            ?: return null
        val modelChoice = app.conversations.runMainChoice(conversationId) as? ModelChoice.Model
        val snap = supervision.snapshot(conversationId)
        val turns = page.turns.map { t ->
            ControlTurnView(t.index, t.userText, t.outcome, t.status, t.note, t.runId, t.steers)
        }
        return ControlConversationDetail(
            conversationId = conversationId,
            title = page.title,
            totalTurns = page.total,
            from = page.from,
            modelConfigId = modelChoice?.configId,
            turns = turns,
            activeSnapshot = snap,
        )
    }

    override fun createConversation(title: String?): String {
        val id = app.conversations.newConversation()
        if (!title.isNullOrBlank()) app.conversations.setTitle(id, title.trim())
        return id
    }

    override fun runningSnapshots(): List<SupervisedTaskSnapshot> =
        app.taskState.runs.value.map { run ->
            AndroidSupervisionPort.fromLiveState(
                taskId = run.mcpExternalId ?: run.conversationId,
                goal = run.goal,
                state = run.state.value,
                activities = run.activities.value,
                runId = run.runId.value,
                conversationId = run.conversationId,
            )
        }

    override fun taskSnapshot(taskId: String): SupervisedTaskSnapshot? = supervision.snapshot(taskId)

    override fun startTask(goal: String, conversationId: String?, modelConfigId: String?, requestId: String?): ControlStartResult {
        if (globalPaused()) {
            return ControlStartResult.Rejected("phone_paused", "手机当前处于全局暂停状态，请先恢复后再启动任务", 503)
        }
        val cleanGoal = goal.trim()
        if (cleanGoal.isEmpty()) return ControlStartResult.Rejected("invalid_argument", "任务目标不能为空", 400)
        val convId = conversationId?.trim()?.takeIf { it.isNotEmpty() } ?: app.conversations.newConversation()
        if (!modelConfigId.isNullOrBlank()) {
            val m = switchModel(modelConfigId, convId)
            if (m is ControlActionResult.Rejected) return ControlStartResult.Rejected(m.code, m.message, m.status)
        }
        val liveExisting = app.taskState.runs.value.firstOrNull { it.conversationId == convId }
        if (liveExisting != null && liveExisting.state.value !is com.wangzan101.mika.core.agent.TaskState.Terminal) {
            liveExisting.steerSupervised(cleanGoal, requestId ?: UUID.randomUUID().toString())
            val snap = AndroidSupervisionPort.fromLiveState(convId, liveExisting.goal, liveExisting.state.value, liveExisting.activities.value, liveExisting.runId.value, convId)
            return ControlStartResult.Started(convId, convId, snap)
        }
        return try {
            TaskService.start(app, cleanGoal, conversationId = convId, messageId = requestId)
            val snap = AndroidSupervisionPort.fromLiveState(convId, cleanGoal, com.wangzan101.mika.core.agent.TaskState.Running(0, "正在启动工作 AI"), emptyList(), conversationId = convId)
            ControlStartResult.Started(convId, convId, snap)
        } catch (e: Exception) {
            ControlStartResult.Rejected("start_failed", "手机启动任务失败: ${e.message ?: e::class.simpleName}", 503)
        }
    }

    override fun steerTask(taskId: String, text: String, messageId: String): Boolean {
        val run = findRun(taskId) ?: return false
        return run.steerSupervised(text, messageId)
    }

    override fun pauseTask(taskId: String): ControlActionResult {
        val run = findRun(taskId) ?: return ControlActionResult.Rejected("task_not_running", "任务当前未在运行，无法暂停", 409)
        run.manualControl.pauseForSteer()
        return ControlActionResult.Ok("已向任务发送安全暂停指令", taskId)
    }

    override fun resumeTask(taskId: String, checkpointPrompt: String?): ControlActionResult {
        val run = findRun(taskId)
        if (run != null) {
            run.resume()
            return ControlActionResult.Ok("已恢复继续执行", taskId)
        }
        val snap = taskSnapshot(taskId) ?: return ControlActionResult.Rejected("task_not_found", "未找到任务 $taskId", 404)
        val prompt = checkpointPrompt?.takeIf { it.isNotBlank() } ?: snap.goal
        return when (val r = restartTask(taskId, prompt)) {
            is ControlStartResult.Started -> ControlActionResult.Ok("任务原进程已停止，已从检查点重新拉起执行", r.taskId)
            is ControlStartResult.Rejected -> ControlActionResult.Rejected(r.code, r.message, r.status)
        }
    }

    override fun cancelTask(taskId: String): ControlActionResult {
        val id = taskId.trim()
        val runs = app.taskState.runs
        val run = findRun(id) ?: run {
            // A relay retry is safe after the original request was disconnected mid-cancel.
            val snapshot = taskSnapshot(id)
            val current = runs.value
            return if (snapshot?.status == "cancelled" && current.none { it.matchesTask(id) }) {
                ControlActionResult.Ok("任务已取消，已从运行列表移除", id,
                    taskStatus = "cancelled", runningCount = current.size)
            } else ControlActionResult.Rejected("task_not_running", "任务当前未在运行", 409)
        }
        if (run.state.value !is TaskState.Terminal) {
            // Service cancellation is serialized with queued starts. A conversation ID is not a run key.
            try {
                TaskService.cancel(app, run.key)
            } catch (_: IllegalStateException) {
                return ControlActionResult.Rejected("cancel_dispatch_failed", "系统未接收取消请求", 503)
            }
        }
        // The HTTP route is synchronous, but runs on a cancellable relay worker (not the UI or
        // WebSocket reader). Wait for the authoritative state and registry, not an intent ack.
        val result = runBlocking {
            withTimeoutOrNull(CANCEL_ACK_MS) {
                combine(run.state, runs) { state, current -> state to current }.first { (state, current) ->
                    state is TaskState.Terminal && current.none { it === run }
                }
            }
        } ?: return ControlActionResult.Rejected("cancel_unconfirmed", "取消请求已发送，尚未确认任务结束", 504)
        if (result.first != TaskState.Cancelled) {
            return ControlActionResult.Rejected("cancel_lost_race", "任务已先行结束，未被取消", 409)
        }
        val current = runs.value
        if (current.any { it.matchesTask(id) }) {
            return ControlActionResult.Rejected("cancel_superseded", "原运行已取消，但同一任务标识下有新运行", 409)
        }
        return ControlActionResult.Ok("任务已取消，已从运行列表移除", id,
            taskStatus = "cancelled", runningCount = current.size)
    }

    override fun restartTask(taskId: String, prompt: String): ControlStartResult {
        val snap = taskSnapshot(taskId)
        val convId = snap?.conversationId ?: app.conversations.takeIf { it.exists(taskId) }?.let { taskId } ?: app.conversations.newConversation()
        return startTask(prompt, convId, modelConfigId = null, requestId = null)
    }

    override fun answerTask(taskId: String, text: String): ControlActionResult {
        val run = findRun(taskId) ?: return ControlActionResult.Rejected("task_not_running", "任务未在运行", 409)
        var accepted = true
        run.answer(text) { accepted = false }
        return if (accepted) ControlActionResult.Ok("已提交回答", taskId)
        else ControlActionResult.Rejected("not_waiting_input", "当前任务不在等待文本回答状态", 409)
    }

    override fun toolOptions(): List<ControlToolOption> =
        selfConfig.options().map { o ->
            ControlToolOption(o.key, o.label, o.value, o.choices)
        }

    override fun setToolOption(key: String, value: String): ControlActionResult {
        val err = selfConfig.set(key, value)
        return if (err == null) ControlActionResult.Ok("已更新设置 $key = $value")
        else ControlActionResult.Rejected("invalid_argument", err, 400)
    }

    private fun TaskRun.matchesTask(taskId: String): Boolean =
        conversationId == taskId || mcpExternalId == taskId

    private fun findRun(taskId: String): TaskRun? {
        val clean = taskId.trim()
        return app.taskState.runs.value.firstOrNull { it.matchesTask(clean) }
    }

    companion object {
        private const val PROVIDER_PREFIX = "provider:"
        // Leave time for the gateway to return the explicit error before its 10-second deadline.
        private const val CANCEL_ACK_MS = 8_000L
    }
}
