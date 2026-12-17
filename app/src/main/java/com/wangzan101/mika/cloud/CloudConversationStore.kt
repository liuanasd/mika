package com.wangzan101.mika.cloud

import android.content.Context
import android.util.AtomicFile
import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.core.cloud.CloudConversationTurn
import com.wangzan101.mika.settings.KeystoreKeyCipher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
internal data class CloudConversationTurnRecord(
    val role: String,
    val text: String,
    val taskId: String = "",
    val createdAtMs: Long = 0L,
)

@Serializable
internal data class CloudConversationThread(
    val conversationId: String,
    val scope: String,
    val title: String,
    val turns: List<CloudConversationTurnRecord> = emptyList(),
    val taskIds: List<String> = emptyList(),
    val lastTaskId: String = "",
    val verifiedFacts: List<String> = emptyList(),
    val draft: String = "",
    val updatedAtMs: Long = 0L,
)

@Serializable
internal data class CloudConversationSnapshot(
    val activeConversationId: String = "",
    val threads: List<CloudConversationThread> = emptyList(),
)

/**
 * Pure in-memory conversation state machine decoupling `conversationId` from `taskId`.
 * Supports continuing old finished sessions with follow-up chat OR launching chained device tasks
 * that inherit verified facts, while preserving per-conversation drafts across process restarts.
 */
internal class CloudConversationEngine(
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val maxThreads: Int = 20,
    private val maxTurnsPerThread: Int = 40,
    private val maxFactsPerThread: Int = 12,
) {
    private val threads = mutableListOf<CloudConversationThread>()
    private var activeId: String = ""

    @Synchronized fun activeConversationId(): String = activeId

    @Synchronized fun listThreads(): List<CloudConversationThread> = threads.toList()

    @Synchronized fun get(conversationId: String): CloudConversationThread? =
        threads.firstOrNull { it.conversationId == conversationId }

    @Synchronized fun findByTaskId(taskId: String): CloudConversationThread? =
        threads.firstOrNull { taskId in it.taskIds || it.lastTaskId == taskId }

    @Synchronized fun ensureActive(scope: String): CloudConversationThread {
        threads.firstOrNull { it.conversationId == activeId && it.scope == scope }?.let { return it }
        threads.firstOrNull { it.scope == scope }?.let {
            activeId = it.conversationId
            return it
        }
        return createConversation(scope)
    }

    @Synchronized fun createConversation(scope: String, title: String = "新对话"): CloudConversationThread {
        val conv = CloudConversationThread(
            conversationId = "conv_" + newPlanId(),
            scope = scope,
            title = title.ifBlank { "新对话" }.take(32),
            updatedAtMs = clockMs(),
        )
        threads.add(0, conv)
        trimThreads()
        activeId = conv.conversationId
        return conv
    }

    @Synchronized fun selectConversation(conversationId: String): CloudConversationThread? {
        val found = threads.firstOrNull { it.conversationId == conversationId } ?: return null
        activeId = found.conversationId
        return found
    }

    @Synchronized fun appendTurn(
        conversationId: String,
        role: String,
        text: String,
        taskId: String = "",
    ): CloudConversationThread? {
        val clean = text.trim()
        if (clean.isEmpty() || !PlanPrivacy.validTranscript(clean)) return null
        val idx = threads.indexOfFirst { it.conversationId == conversationId }
        if (idx < 0) return null
        val old = threads[idx]
        val nextTurns = (old.turns + CloudConversationTurnRecord(role, clean, taskId, clockMs()))
            .takeLast(maxTurnsPerThread)
        val nextTitle = if (old.title == "新对话" && role == "user") clean.take(28) else old.title
        val updated = old.copy(
            title = nextTitle,
            turns = nextTurns,
            updatedAtMs = clockMs(),
        )
        moveToFront(idx, updated)
        return updated
    }

    @Synchronized fun updateDraft(conversationId: String, draft: String): CloudConversationThread? {
        val idx = threads.indexOfFirst { it.conversationId == conversationId }
        if (idx < 0) return null
        val old = threads[idx]
        val bounded = draft.take(CloudApi.MAX_INTENT)
        if (old.draft == bounded) return old
        val updated = old.copy(draft = bounded)
        threads[idx] = updated
        return updated
    }

    @Synchronized fun attachTaskOutcome(conversationId: String, status: PlanStatus): CloudConversationThread {
        val targetId = conversationId.ifBlank { activeId }
        val existingIdx = threads.indexOfFirst { it.conversationId == targetId && it.scope == status.scope }
        val base = if (existingIdx >= 0) {
            threads[existingIdx]
        } else {
            createConversation(status.scope, status.canvasTitle().ifBlank { "任务会话" })
        }
        val idx = threads.indexOfFirst { it.conversationId == base.conversationId }
        val nextTaskIds = (base.taskIds + status.taskId).distinct().takeLast(20)
        val cleanGoal = status.goal.trim().takeIf { it.isNotEmpty() && PlanPrivacy.validTranscript(it) }.orEmpty()
        val cleanSummary = status.message.trim().takeIf { it.isNotEmpty() && PlanPrivacy.safeLabel(it, 512) && !PlanPrivacy.protected(it) }.orEmpty()

        val turns = base.turns.toMutableList()
        if (cleanGoal.isNotEmpty() && turns.none { it.taskId == status.taskId && it.role == "user" }) {
            turns += CloudConversationTurnRecord("user", cleanGoal, status.taskId, status.startedAt.takeIf { it > 0L } ?: clockMs())
        }
        if (cleanSummary.isNotEmpty() && turns.none { it.taskId == status.taskId && it.role == "assistant" }) {
            turns += CloudConversationTurnRecord("assistant", cleanSummary, status.taskId, status.endedAt.takeIf { it > 0L } ?: clockMs())
        }
        val facts = base.verifiedFacts.toMutableList()
        if (status.verifiedOutcome && cleanSummary.isNotEmpty()) {
            val fact = cleanSummary.removePrefix("已核对：").trim().take(160)
            if (fact.isNotEmpty() && fact !in facts) {
                facts += fact
            }
        }
        val title = if (base.title == "新对话" && cleanGoal.isNotEmpty()) status.canvasTitle().take(28) else base.title
        val updated = base.copy(
            title = title,
            turns = turns.takeLast(maxTurnsPerThread),
            taskIds = nextTaskIds,
            lastTaskId = status.taskId,
            verifiedFacts = facts.takeLast(maxFactsPerThread),
            updatedAtMs = clockMs(),
        )
        moveToFront(idx, updated)
        activeId = updated.conversationId
        return updated
    }

    @Synchronized fun dialogueFor(conversationId: String, limit: Int = 12): List<CloudConversationTurn> {
        val conv = get(conversationId) ?: return emptyList()
        return conv.turns.takeLast(limit).map { CloudConversationTurn(it.role, it.text) }
    }

    /**
     * Builds a follow-up device goal that carries verified facts from prior tasks in the same
     * conversation while staying strictly within [maxCodePoints] (default `CloudApi.MAX_INTENT`).
     */
    @Synchronized fun buildFollowUpGoal(
        conversationId: String,
        newWish: String,
        maxCodePoints: Int = CloudApi.MAX_INTENT,
    ): String {
        val cleanWish = newWish.trim()
        val conv = get(conversationId) ?: return cleanWish
        if (conv.verifiedFacts.isEmpty()) return cleanWish
        val prefix = "沿用本会话已核实事实：" + conv.verifiedFacts.takeLast(3).joinToString("；") + "。新要求："
        val candidate = prefix + cleanWish
        return if (candidate.codePointCount(0, candidate.length) <= maxCodePoints && PlanPrivacy.validGoal(candidate)) {
            candidate
        } else {
            cleanWish
        }
    }

    @Synchronized fun exportJson(): String =
        Json.encodeToString(CloudConversationSnapshot(activeConversationId = activeId, threads = threads.toList()))

    @Synchronized fun importJson(raw: String, scope: String): Boolean = runCatching {
        val snap = Json.decodeFromString<CloudConversationSnapshot>(raw)
        threads.clear()
        val filtered = snap.threads.filter { it.scope == scope }.distinctBy { it.conversationId }.take(maxThreads)
        threads.addAll(filtered)
        activeId = snap.activeConversationId.takeIf { id -> filtered.any { it.conversationId == id } }
            ?: filtered.firstOrNull()?.conversationId.orEmpty()
        true
    }.getOrDefault(false)

    private fun moveToFront(idx: Int, updated: CloudConversationThread) {
        if (idx >= 0 && idx < threads.size) threads.removeAt(idx)
        threads.add(0, updated)
        trimThreads()
    }

    private fun trimThreads() {
        while (threads.size > maxThreads) {
            threads.removeAt(threads.lastIndex)
        }
    }
}

/**
 * Encrypted on-disk store for [CloudConversationEngine], scoped by device `consentScope`.
 * Persists conversation threads, turns, verified facts, drafts, and active conversation across
 * app restarts without storing screenshots, raw trees, or S1/S2 secrets.
 */
internal class CloudConversationStore(private val app: Context) {
    private val key = KeystoreKeyCipher("mika-cloud-conversations-v1")
    private val engine = CloudConversationEngine()
    private val threadsFlow = MutableStateFlow<List<CloudConversationThread>>(emptyList())
    private val activeIdFlow = MutableStateFlow<String>("")
    val threads = threadsFlow.asStateFlow()
    val activeConversationId = activeIdFlow.asStateFlow()
    private val binding = Any()
    private val disk = Any()
    @Volatile private var owner: String? = null

    fun unbind() = synchronized(binding) {
        owner = null
        threadsFlow.value = emptyList()
        activeIdFlow.value = ""
    }

    private fun file(scope: String): AtomicFile {
        require(Regex("[0-9a-f]{64}").matches(scope))
        return AtomicFile(File(app.noBackupFilesDir, "mika-cloud-conversations-$scope.bin"))
    }

    fun bind(scope: String, current: () -> Boolean) = synchronized(disk) {
        if (scope == owner) return
        val restored = runCatching {
            val encrypted = file(scope).openRead().use {
                check(it.channel.size() in 1L..MAX_BYTES.toLong())
                it.readBytes()
            }
            key.decrypt(encrypted).decodeToString()
        }.getOrNull()
        synchronized(binding) {
            if (!current()) return
            owner = scope
            if (restored != null) {
                engine.importJson(restored, scope)
            } else {
                engine.importJson(Json.encodeToString(CloudConversationSnapshot()), scope)
            }
            publishLocked()
        }
    }

    fun ensureActive(scope: String, current: () -> Boolean): CloudConversationThread {
        bind(scope, current)
        val conv = synchronized(binding) {
            engine.ensureActive(scope).also { publishLocked() }
        }
        persist(scope, current)
        return conv
    }

    fun createNew(scope: String, current: () -> Boolean): CloudConversationThread {
        bind(scope, current)
        val conv = synchronized(binding) {
            engine.createConversation(scope).also { publishLocked() }
        }
        persist(scope, current)
        return conv
    }

    fun select(conversationId: String, scope: String, current: () -> Boolean): CloudConversationThread? {
        bind(scope, current)
        val conv = synchronized(binding) {
            engine.selectConversation(conversationId)?.also { publishLocked() }
        }
        if (conv != null) persist(scope, current)
        return conv
    }

    fun openForTask(status: PlanStatus, current: () -> Boolean): CloudConversationThread {
        bind(status.scope, current)
        val conv = synchronized(binding) {
            val existing = status.conversationId.takeIf { it.isNotBlank() }?.let { engine.selectConversation(it) }
                ?: engine.findByTaskId(status.taskId)?.let { engine.selectConversation(it.conversationId) }
            val resolved = existing ?: engine.attachTaskOutcome("", status)
            publishLocked()
            resolved
        }
        persist(status.scope, current)
        return conv
    }

    fun appendTurn(scope: String, conversationId: String, role: String, text: String, current: () -> Boolean) {
        bind(scope, current)
        synchronized(binding) {
            if (!current() || owner != scope) return
            val id = conversationId.ifBlank { engine.ensureActive(scope).conversationId }
            engine.appendTurn(id, role, text)
            publishLocked()
        }
        persist(scope, current)
    }

    fun saveDraft(scope: String, conversationId: String, draft: String, current: () -> Boolean) {
        bind(scope, current)
        synchronized(binding) {
            if (!current() || owner != scope) return
            val id = conversationId.ifBlank { engine.ensureActive(scope).conversationId }
            engine.updateDraft(id, draft)
            publishLocked()
        }
        persist(scope, current)
    }

    fun attachTaskOutcome(conversationId: String, status: PlanStatus, current: () -> Boolean) {
        bind(status.scope, current)
        synchronized(binding) {
            if (!current() || owner != status.scope) return
            engine.attachTaskOutcome(conversationId, status)
            publishLocked()
        }
        persist(status.scope, current)
    }

    fun dialogueFor(conversationId: String): List<CloudConversationTurn> = synchronized(binding) {
        engine.dialogueFor(conversationId)
    }

    fun buildFollowUpGoal(conversationId: String, wish: String): String = synchronized(binding) {
        engine.buildFollowUpGoal(conversationId, wish)
    }

    private fun publishLocked() {
        threadsFlow.value = engine.listThreads()
        activeIdFlow.value = engine.activeConversationId()
    }

    private fun persist(scope: String, current: () -> Boolean) {
        synchronized(disk) {
            val raw = synchronized(binding) {
                if (!current() || owner != scope) return
                engine.exportJson().encodeToByteArray()
            }
            runCatching {
                check(raw.size < MAX_BYTES)
                val data = key.encrypt(raw)
                check(data.size <= MAX_BYTES)
                val target = file(scope)
                val out = target.startWrite()
                try {
                    out.write(data)
                    target.finishWrite(out)
                } catch (e: Exception) {
                    target.failWrite(out)
                    throw e
                }
            }
        }
    }

    private companion object {
        const val MAX_BYTES = 1024 * 1024
    }
}
