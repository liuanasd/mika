package com.wangzan101.mika.cloud

import android.content.Context
import android.util.AtomicFile
import com.wangzan101.mika.settings.KeystoreKeyCipher
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class PlanTimelineStep(
    val step: Int,
    val stageLabel: String,
    val thoughtSummary: String,
    val action: String = "",
    val result: String = "",
    val webSearchStatus: String = "",
)

/** Offsets into the existing display transcript only; no additional user content. */
@Serializable
internal data class PlanTurnBoundary(val initialLength: Int, val afterStep: Int)

internal const val DISPLAY_AMENDMENT = "；补充要求："

@Serializable
internal data class PlanStatus(
    val taskId: String, val scope: String, val step: Int, val state: String, val message: String,
    val unresolved: Boolean = false,
    val goal: String = "",
    val stageLabel: String = "",
    val thoughtSummary: String = "",
    val timeline: List<PlanTimelineStep> = emptyList(),
    val startedAt: Long = 0L,
    val goalRevision: Int = 1,
    val resumeAllowed: Boolean = true,
    val turnBoundaries: List<PlanTurnBoundary> = emptyList(),
    val endedAt: Long = 0L,
    val conversationId: String = "",
    // Live presentation only, never restored from a replay or used as proof.
    @kotlinx.serialization.Transient val modelSummaryStep: Int = 0,
    // Ephemeral dashboard edit capability, not the network action ID or a grant to replay.
    @kotlinx.serialization.Transient val folderWindow: String? = null,
) {
    val running get() = state == "RUNNING"
    val paused get() = state == "PAUSED"
    val held get() = state == "PAUSED_FOR_HUMAN" || paused
    val groupedFolder get() = isGroupedFolderWish(goal)
    val canResume get() = held && resumeAllowed && !unresolved && goal.isNotBlank() &&
        (!groupedFolder || folderWindow != null)
    val verifiedOutcome get() = state == "VERIFIED_DONE" && !unresolved
    // One title for the canvas, drawer and island. Local uncertainty outranks remote labels.
    val outcomeLabel get() = when {
        unresolved || state == "UNKNOWN" -> "结果待核实"
        verifiedOutcome -> "已完成"
        state == "PARTIAL_DONE" -> "部分完成"
        state == "FALSE_DONE" -> "未达标"
        state == "CANCELLED" -> "已停止"
        else -> "未完成"
    }
    override fun toString() = "PlanStatus(taskId=$taskId, step=$step, state=$state)"
}

/**
 * Encrypted local replay of user-facing content, never an execution grant.
 * No screenshots, node trees, input_text arguments, consent headers or upstream
 * traces. Only finished tasks survive process death. A replay needs a new tap.
 */
internal class V2PlanHistory(private val app: Context) {
    private val key = KeystoreKeyCipher("mika-plan-history-v2")
    private val mutable = MutableStateFlow<List<PlanStatus>>(emptyList())
    val entries = mutable.asStateFlow()
    private val binding = Any()
    private val disk = Any()
    @Volatile private var owner: String? = null

    fun unbind() = synchronized(binding) {
        owner = null
        mutable.value = emptyList()
    }

    private fun file(scope: String): AtomicFile {
        require(Regex("[0-9a-f]{64}").matches(scope))
        return AtomicFile(File(app.noBackupFilesDir, "mika-plan-history-$scope.bin"))
    }

    private fun read(scope: String): List<PlanStatus> = runCatching {
        val encrypted = file(scope).openRead().use {
            check(it.channel.size() in 1L..MAX_BYTES.toLong())
            it.readBytes()
        }
        Json.decodeFromString<List<PlanStatus>>(key.decrypt(encrypted).decodeToString())
            .filter { it.scope == scope && !it.running && !it.held && it.timeline.size <= 2048 }
            .distinctBy { it.taskId }.take(LIMIT)
    }.getOrDefault(emptyList())

    // All disk and Keystore work is on an IO dispatcher, outside the runtime
    // identity monitor. Retiring the current device never waits for a disk write.
    fun bind(scope: String, current: () -> Boolean) = synchronized(disk) {
        if (scope == owner) return
        val restored = read(scope)
        synchronized(binding) {
            if (current()) {
                owner = scope
                mutable.value = restored
            }
        }
    }

    fun record(status: PlanStatus, current: () -> Boolean) = synchronized(disk) {
        val scope = status.scope
        bind(scope, current)
        val next = synchronized(binding) {
            if (!current() || owner != scope) return
            val goal = status.goal.takeIf(PlanPrivacy::validTranscript).orEmpty()
            val entry = status.copy(
                goal = goal,
                turnBoundaries = if (goal.isEmpty()) emptyList() else status.turnBoundaries,
                endedAt = System.currentTimeMillis(),
            )
            // Preserve complete task timelines rather than repeatedly serializing many
            // hours of history and then slicing through older tasks at a byte boundary.
            var steps = 0
            (listOf(entry) + mutable.value.filterNot { it.taskId == status.taskId })
                .take(LIMIT).takeWhile { steps += it.timeline.size; steps <= 3_072 }
                .also { mutable.value = it }
        }
        // A full disk or locked key cannot change the actual task disposition.
        runCatching {
            var count = next.size
            var raw = Json.encodeToString(next).encodeToByteArray()
            while (raw.size > MAX_BYTES - 128 && count > 1) {
                raw = Json.encodeToString(next.take(--count)).encodeToByteArray()
            }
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
        Unit
    }

    private companion object {
        const val LIMIT = 20
        const val MAX_BYTES = 2 * 1024 * 1024
    }
}
