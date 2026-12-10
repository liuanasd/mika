package com.wangzan101.mika.knowledge

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.wangzan101.mika.core.learn.replay.DistilledTrajectory
import com.wangzan101.mika.core.learn.replay.DistilledTrajectoryStore
import com.wangzan101.mika.core.learn.replay.ReplayPolicy
import com.wangzan101.mika.core.learn.replay.SafeTrajectoryDistiller

/**
 * 本地 SQLite 蒸馏轨迹存储（`distilled_trajectories`）：
 * 仅持久化静态确定性导航片段或 `non_replayable` 标记，支持按归一化意图检索、成功/失败计数更新与远程只读诊断统计。
 */
class TrajectorySqliteStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION),
    DistilledTrajectoryStore {

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS distilled_trajectories (
                id TEXT PRIMARY KEY NOT NULL,
                normalized_intent TEXT NOT NULL,
                entry_package TEXT,
                entry_intent_uri TEXT,
                steps_json TEXT NOT NULL,
                success_count INTEGER NOT NULL DEFAULT 1,
                fail_count INTEGER NOT NULL DEFAULT 0,
                last_used_at INTEGER NOT NULL,
                replay_policy TEXT NOT NULL CHECK (replay_policy IN ('safe_static', 'non_replayable'))
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_traj_intent ON distilled_trajectories (normalized_intent)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_traj_policy ON distilled_trajectories (replay_policy, success_count DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    @Synchronized
    override fun upsert(trajectory: DistilledTrajectory) {
        val db = writableDatabase
        val existing = queryByNormalizedIntent(db, trajectory.normalizedIntent)
        val cv = ContentValues().apply {
            if (existing != null) {
                put("id", existing.id)
                put("normalized_intent", trajectory.normalizedIntent)
                put("entry_package", trajectory.entryPackage)
                put("entry_intent_uri", trajectory.entryIntentUri)
                put("steps_json", trajectory.stepsJson)
                put("success_count", existing.successCount + 1)
                put("fail_count", if (trajectory.replayPolicy == ReplayPolicy.SAFE_STATIC.wire) 0 else existing.failCount)
                put("last_used_at", trajectory.lastUsedAt)
                put("replay_policy", trajectory.replayPolicy)
            } else {
                put("id", trajectory.id)
                put("normalized_intent", trajectory.normalizedIntent)
                put("entry_package", trajectory.entryPackage)
                put("entry_intent_uri", trajectory.entryIntentUri)
                put("steps_json", trajectory.stepsJson)
                put("success_count", trajectory.successCount)
                put("fail_count", trajectory.failCount)
                put("last_used_at", trajectory.lastUsedAt)
                put("replay_policy", trajectory.replayPolicy)
            }
        }
        db.insertWithOnConflict("distilled_trajectories", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    override fun findBestMatch(normalizedIntent: String): DistilledTrajectory? {
        val db = readableDatabase
        queryByNormalizedIntent(db, normalizedIntent)
            ?.takeIf { it.isEligibleForReplay() }
            ?.let { return it }

        val candidates = listSafeStatic(db, 100).filter { it.isEligibleForReplay() }
        return candidates
            .map { it to SafeTrajectoryDistiller.intentSimilarity(normalizedIntent, it.normalizedIntent) }
            .filter { it.second >= SafeTrajectoryDistiller.MIN_MATCH_SIMILARITY }
            .maxWithOrNull(compareBy<Pair<DistilledTrajectory, Double>> { it.second }.thenBy { it.first.successCount })
            ?.first
    }

    @Synchronized
    override fun recordSuccess(id: String, nowMs: Long) {
        writableDatabase.execSQL(
            "UPDATE distilled_trajectories SET success_count = success_count + 1, last_used_at = ? WHERE id = ?",
            arrayOf<Any>(nowMs, id),
        )
    }

    @Synchronized
    override fun recordFailure(id: String, nowMs: Long) {
        writableDatabase.execSQL(
            "UPDATE distilled_trajectories SET fail_count = fail_count + 1, last_used_at = ? WHERE id = ?",
            arrayOf<Any>(nowMs, id),
        )
    }

    @Synchronized
    override fun listAll(limit: Int): List<DistilledTrajectory> {
        val out = mutableListOf<DistilledTrajectory>()
        readableDatabase.query(
            "distilled_trajectories",
            COLUMNS,
            null,
            null,
            null,
            null,
            "last_used_at DESC",
            limit.coerceIn(1, 200).toString(),
        ).use { c ->
            while (c.moveToNext()) out += readRow(c)
        }
        return out
    }

    @Synchronized
    override fun count(): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM distilled_trajectories", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }

    private fun queryByNormalizedIntent(db: SQLiteDatabase, intent: String): DistilledTrajectory? =
        db.query(
            "distilled_trajectories",
            COLUMNS,
            "normalized_intent = ?",
            arrayOf(intent),
            null,
            null,
            "success_count DESC, last_used_at DESC",
            "1",
        ).use { c -> if (c.moveToFirst()) readRow(c) else null }

    private fun listSafeStatic(db: SQLiteDatabase, limit: Int): List<DistilledTrajectory> {
        val out = mutableListOf<DistilledTrajectory>()
        db.query(
            "distilled_trajectories",
            COLUMNS,
            "replay_policy = ? AND fail_count < ?",
            arrayOf(ReplayPolicy.SAFE_STATIC.wire, DistilledTrajectory.MAX_ALLOWED_FAILURES.toString()),
            null,
            null,
            "success_count DESC, last_used_at DESC",
            limit.toString(),
        ).use { c ->
            while (c.moveToNext()) out += readRow(c)
        }
        return out
    }

    private fun readRow(c: android.database.Cursor): DistilledTrajectory = DistilledTrajectory(
        id = c.getString(0),
        normalizedIntent = c.getString(1),
        entryPackage = if (c.isNull(2)) null else c.getString(2),
        entryIntentUri = if (c.isNull(3)) null else c.getString(3),
        stepsJson = c.getString(4),
        successCount = c.getInt(5),
        failCount = c.getInt(6),
        lastUsedAt = c.getLong(7),
        replayPolicy = c.getString(8),
    )

    companion object {
        private const val DB_NAME = "mika_trajectories.db"
        private const val DB_VERSION = 1
        private val COLUMNS = arrayOf(
            "id", "normalized_intent", "entry_package", "entry_intent_uri",
            "steps_json", "success_count", "fail_count", "last_used_at", "replay_policy",
        )

        @Volatile private var instance: TrajectorySqliteStore? = null

        fun shared(context: Context): TrajectorySqliteStore =
            instance ?: synchronized(this) {
                instance ?: TrajectorySqliteStore(context.applicationContext).also { instance = it }
            }
    }
}
