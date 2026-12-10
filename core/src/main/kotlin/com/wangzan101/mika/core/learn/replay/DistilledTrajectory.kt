package com.wangzan101.mika.core.learn.replay

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

enum class ReplayPolicy(val wire: String) {
    SAFE_STATIC("safe_static"),
    NON_REPLAYABLE("non_replayable"),
    ;

    companion object {
        fun fromWire(value: String?): ReplayPolicy =
            entries.firstOrNull { it.wire == value } ?: NON_REPLAYABLE
    }
}

@Serializable
data class DistilledStep(
    val tool: String,
    val action: String,
    val resourceId: String? = null,
    val text: String? = null,
    val contentDesc: String? = null,
    val expectedPackage: String? = null,
    val expectedPageTexts: List<String> = emptyList(),
    val argsJson: String = "{}",
)

@Serializable
data class DistilledTrajectory(
    val id: String,
    val normalizedIntent: String,
    val entryPackage: String? = null,
    val entryIntentUri: String? = null,
    val stepsJson: String = "[]",
    val successCount: Int = 1,
    val failCount: Int = 0,
    val lastUsedAt: Long = 0L,
    val replayPolicy: String = ReplayPolicy.SAFE_STATIC.wire,
) {
    fun steps(): List<DistilledStep> =
        runCatching { JSON.decodeFromString<List<DistilledStep>>(stepsJson) }.getOrDefault(emptyList())

    fun isEligibleForReplay(): Boolean =
        replayPolicy == ReplayPolicy.SAFE_STATIC.wire &&
            successCount >= 1 &&
            failCount < MAX_ALLOWED_FAILURES &&
            successCount >= failCount &&
            (entryIntentUri != null || entryPackage != null || steps().isNotEmpty())

    companion object {
        const val MAX_ALLOWED_FAILURES = 3
        val JSON: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun encodeSteps(steps: List<DistilledStep>): String = JSON.encodeToString(steps)
    }
}

interface DistilledTrajectoryStore {
    fun upsert(trajectory: DistilledTrajectory)
    fun findBestMatch(normalizedIntent: String): DistilledTrajectory?
    fun recordSuccess(id: String, nowMs: Long)
    fun recordFailure(id: String, nowMs: Long)
    fun listAll(limit: Int = 50): List<DistilledTrajectory>
    fun count(): Int
}

/** 轻量内存实现，用于单元测试与无数据库环境。 */
class InMemoryDistilledTrajectoryStore : DistilledTrajectoryStore {
    private val map = LinkedHashMap<String, DistilledTrajectory>()

    @Synchronized
    override fun upsert(trajectory: DistilledTrajectory) {
        val existing = map.values.firstOrNull { it.normalizedIntent == trajectory.normalizedIntent }
        if (existing != null) {
            map[existing.id] = trajectory.copy(
                id = existing.id,
                successCount = existing.successCount + 1,
                failCount = if (trajectory.replayPolicy == ReplayPolicy.SAFE_STATIC.wire) 0 else existing.failCount,
            )
        } else {
            map[trajectory.id] = trajectory
        }
    }

    @Synchronized
    override fun findBestMatch(normalizedIntent: String): DistilledTrajectory? {
        val eligible = map.values.filter { it.isEligibleForReplay() }
        if (eligible.isEmpty()) return null
        eligible.firstOrNull { it.normalizedIntent == normalizedIntent }?.let { return it }
        return eligible
            .map { it to SafeTrajectoryDistiller.intentSimilarity(normalizedIntent, it.normalizedIntent) }
            .filter { it.second >= SafeTrajectoryDistiller.MIN_MATCH_SIMILARITY }
            .maxWithOrNull(compareBy<Pair<DistilledTrajectory, Double>> { it.second }.thenBy { it.first.successCount })
            ?.first
    }

    @Synchronized
    override fun recordSuccess(id: String, nowMs: Long) {
        map[id]?.let {
            map[id] = it.copy(successCount = it.successCount + 1, lastUsedAt = nowMs)
        }
    }

    @Synchronized
    override fun recordFailure(id: String, nowMs: Long) {
        map[id]?.let {
            map[id] = it.copy(failCount = it.failCount + 1, lastUsedAt = nowMs)
        }
    }

    @Synchronized
    override fun listAll(limit: Int): List<DistilledTrajectory> =
        map.values.sortedByDescending { it.lastUsedAt }.take(limit)

    @Synchronized
    override fun count(): Int = map.size
}
