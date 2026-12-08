package com.wangzan101.mika.skills

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.wangzan101.mika.core.learn.replay.MAX_ROUTE_BYTES
import com.wangzan101.mika.core.learn.replay.MAX_ROUTE_STEPS
import com.wangzan101.mika.core.learn.replay.Route
import com.wangzan101.mika.core.learn.replay.RouteStep
import com.wangzan101.mika.core.learn.replay.RouteStore
import com.wangzan101.mika.core.learn.replay.replacing
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * 本地 SQLite 技能表（`aura_skills.db` -> `skills`）：
 * 存储离线蒸馏后的可复用任务意图、参数槽位数量、关联包名、参数化步骤序列以及成功/失败/失误统计，
 * 实现 `RouteStore` 接口并支持按包名与意图关键词检索。
 */
class SkillDatabase(context: Context, dbName: String = DB_NAME) :
    SQLiteOpenHelper(context.applicationContext, dbName, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_SKILLS (
                id TEXT PRIMARY KEY,
                intent_template TEXT NOT NULL,
                slots_count INTEGER NOT NULL DEFAULT 0,
                packages_json TEXT NOT NULL,
                app_versions_json TEXT NOT NULL,
                steps_json TEXT NOT NULL,
                success_count INTEGER NOT NULL DEFAULT 0,
                fail_count INTEGER NOT NULL DEFAULT 0,
                consecutive_misses INTEGER NOT NULL DEFAULT 0,
                miss_step INTEGER,
                disabled INTEGER NOT NULL DEFAULT 0,
                last_used_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_skills_active_used ON $TABLE_SKILLS (disabled, last_used_ms DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_skills_template ON $TABLE_SKILLS (intent_template)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    companion object {
        const val DB_NAME = "aura_skills.db"
        const val DB_VERSION = 1
        const val TABLE_SKILLS = "skills"
    }
}

class SqliteSkillStore(
    private val dbHelper: SkillDatabase,
    private val maxSkills: Int = 300,
) : RouteStore {

    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val strListSer = ListSerializer(String.serializer())
    private val strMapSer = MapSerializer(String.serializer(), String.serializer())
    private val stepsSer = ListSerializer(RouteStep.serializer())

    override fun all(): List<Route> = synchronized(lock) {
        val out = mutableListOf<Route>()
        dbHelper.readableDatabase.query(
            SkillDatabase.TABLE_SKILLS,
            null,
            null,
            null,
            null,
            null,
            "last_used_ms DESC",
        ).use { c ->
            while (c.moveToNext()) {
                runCatching { readRow(c) }.getOrNull()?.let { out += it }
            }
        }
        out
    }

    override fun put(r: Route) = synchronized(lock) {
        upsertLocked(r, failCount = r.consecutiveMisses)
        evictIfNeededLocked()
    }

    override fun putReplacing(r: Route) = synchronized(lock) {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            val sig = normalizeTemplateSignature(r.template)
            val candidates = (queryByTemplateLocked(r.template) + queryNormalizedLocked(sig, r.packages))
                .distinctBy { it.id }
            val merged = replacing(r, candidates)
            upsertLocked(merged, failCount = merged.consecutiveMisses)
            candidates.filter { it.id != merged.id }.forEach {
                db.delete(SkillDatabase.TABLE_SKILLS, "id = ?", arrayOf(it.id))
            }
            evictIfNeededLocked()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun setDisabled(id: String, disabled: Boolean) = synchronized(lock) {
        val existing = queryByIdLocked(id) ?: return
        upsertLocked(existing.copy(disabled = disabled), failCount = queryFailCountLocked(id))
    }

    override fun update(id: String, change: (Route) -> Route?) = synchronized(lock) {
        val existing = queryByIdLocked(id) ?: return
        val next = change(existing) ?: return
        upsertLocked(next, failCount = next.consecutiveMisses)
    }

    override fun remove(id: String) = synchronized(lock) {
        dbHelper.writableDatabase.delete(SkillDatabase.TABLE_SKILLS, "id = ?", arrayOf(id))
        Unit
    }

    override fun clear() = synchronized(lock) {
        dbHelper.writableDatabase.delete(SkillDatabase.TABLE_SKILLS, null, null)
        Unit
    }

    override fun count(): Int = synchronized(lock) {
        dbHelper.readableDatabase.rawQuery("SELECT COUNT(*) FROM ${SkillDatabase.TABLE_SKILLS}", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    /** 仅当 SQLite 为空时，幂等迁移历史 FileRouteStore 中的路线技能。 */
    fun migrateFromLegacyIfNeeded(routes: List<Route>): Int = synchronized(lock) {
        if (routes.isEmpty() || count() > 0) return 0
        var migrated = 0
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            for (r in routes) {
                upsertLocked(r, failCount = r.consecutiveMisses)
                migrated++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        migrated
    }

    /** 按意图关键词或包名快速检索可用技能（仅返回未停用条目）。 */
    fun searchActive(query: String, limit: Int = 10): List<Route> = synchronized(lock) {
        val q = query.trim()
        val out = mutableListOf<Route>()
        val sel = if (q.isEmpty()) "disabled = 0" else "disabled = 0 AND (intent_template LIKE ? OR packages_json LIKE ?)"
        val args = if (q.isEmpty()) null else arrayOf("%$q%", "%$q%")
        dbHelper.readableDatabase.query(
            SkillDatabase.TABLE_SKILLS,
            null,
            sel,
            args,
            null,
            null,
            "success_count DESC, last_used_ms DESC",
            limit.coerceIn(1, 50).toString(),
        ).use { c ->
            while (c.moveToNext()) {
                runCatching { readRow(c) }.getOrNull()?.let { out += it }
            }
        }
        out
    }

    /** 记录某条技能一次回放的成败计数；连续失误达到 3 次自动标记停用。 */
    fun recordOutcome(id: String, succeeded: Boolean, missStep: Int? = null, nowMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        val existing = queryByIdLocked(id) ?: return
        val updated = if (succeeded) {
            existing.copy(successes = existing.successes + 1, consecutiveMisses = 0, missStep = null, disabled = false, lastUsedMs = nowMs)
        } else {
            val misses = existing.consecutiveMisses + 1
            existing.copy(consecutiveMisses = misses, missStep = missStep, disabled = misses >= 3, lastUsedMs = nowMs)
        }
        val prevFails = queryFailCountLocked(id)
        upsertLocked(updated, failCount = if (succeeded) prevFails else prevFails + 1, nowMs = nowMs)
    }

    /** 幂等迁移旧版 FileRouteStore 中的路线至 SQLite 技能表。 */
    fun migrateFrom(legacy: RouteStore): Int = synchronized(lock) {
        var imported = 0
        for (r in legacy.all()) {
            if (queryByIdLocked(r.id) == null) {
                runCatching {
                    upsertLocked(r, failCount = r.consecutiveMisses)
                    imported++
                }
            }
        }
        imported
    }

    private fun upsertLocked(r: Route, failCount: Int, nowMs: Long = System.currentTimeMillis()) {
        val stepsJson = json.encodeToString(stepsSer, r.steps)
        require(r.steps.size <= MAX_ROUTE_STEPS && stepsJson.toByteArray().size <= MAX_ROUTE_BYTES) {
            "skill ${r.id} exceeds size limits"
        }
        val cv = ContentValues().apply {
            put("id", r.id)
            put("intent_template", r.template)
            put("slots_count", r.slots)
            put("packages_json", json.encodeToString(strListSer, r.packages))
            put("app_versions_json", json.encodeToString(strMapSer, r.appVersions))
            put("steps_json", stepsJson)
            put("success_count", r.successes)
            put("fail_count", failCount.coerceAtLeast(0))
            put("consecutive_misses", r.consecutiveMisses)
            if (r.missStep != null) put("miss_step", r.missStep) else putNull("miss_step")
            put("disabled", if (r.disabled) 1 else 0)
            put("last_used_ms", r.lastUsedMs)
            put("updated_at_ms", nowMs)
        }
        dbHelper.writableDatabase.insertWithOnConflict(
            SkillDatabase.TABLE_SKILLS,
            null,
            cv,
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    private fun evictIfNeededLocked() {
        val total = count()
        if (total <= maxSkills) return
        val drop = total - maxSkills
        dbHelper.writableDatabase.execSQL(
            "DELETE FROM ${SkillDatabase.TABLE_SKILLS} WHERE id IN " +
                "(SELECT id FROM ${SkillDatabase.TABLE_SKILLS} ORDER BY last_used_ms ASC LIMIT $drop)",
        )
    }

    private fun queryByIdLocked(id: String): Route? =
        dbHelper.readableDatabase.query(SkillDatabase.TABLE_SKILLS, null, "id = ?", arrayOf(id), null, null, null, "1").use { c ->
            if (c.moveToFirst()) runCatching { readRow(c) }.getOrNull() else null
        }

    private fun queryByTemplateLocked(template: String): List<Route> {
        val out = mutableListOf<Route>()
        dbHelper.readableDatabase.query(SkillDatabase.TABLE_SKILLS, null, "intent_template = ?", arrayOf(template), null, null, null).use { c ->
            while (c.moveToNext()) {
                runCatching { readRow(c) }.getOrNull()?.let { out += it }
            }
        }
        return out
    }

    private fun queryNormalizedLocked(normalizedSig: String, packages: List<String>): List<Route> {
        if (normalizedSig.isBlank()) return emptyList()
        val out = mutableListOf<Route>()
        dbHelper.readableDatabase.query(SkillDatabase.TABLE_SKILLS, null, null, null, null, null, null).use { c ->
            while (c.moveToNext()) {
                val r = runCatching { readRow(c) }.getOrNull() ?: continue
                val sameSig = normalizeTemplateSignature(r.template) == normalizedSig
                val pkgOverlap = r.packages.isEmpty() || packages.isEmpty() || r.packages.any { it in packages }
                if (sameSig && pkgOverlap) out += r
            }
        }
        return out
    }

    private fun normalizeTemplateSignature(template: String): String =
        template.trim()
            .lowercase()
            .replace(Regex("\\{\\d+\\}"), "{}")
            .replace(Regex("\\s+"), " ")

    private fun queryFailCountLocked(id: String): Int =
        dbHelper.readableDatabase.query(SkillDatabase.TABLE_SKILLS, arrayOf("fail_count"), "id = ?", arrayOf(id), null, null, null, "1").use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }

    private fun readRow(c: android.database.Cursor): Route {
        val missIdx = c.getColumnIndexOrThrow("miss_step")
        return Route(
            id = c.getString(c.getColumnIndexOrThrow("id")),
            template = c.getString(c.getColumnIndexOrThrow("intent_template")),
            slots = c.getInt(c.getColumnIndexOrThrow("slots_count")),
            packages = json.decodeFromString(strListSer, c.getString(c.getColumnIndexOrThrow("packages_json"))),
            appVersions = json.decodeFromString(strMapSer, c.getString(c.getColumnIndexOrThrow("app_versions_json"))),
            steps = json.decodeFromString(stepsSer, c.getString(c.getColumnIndexOrThrow("steps_json"))),
            successes = c.getInt(c.getColumnIndexOrThrow("success_count")),
            consecutiveMisses = c.getInt(c.getColumnIndexOrThrow("consecutive_misses")),
            missStep = if (c.isNull(missIdx)) null else c.getInt(missIdx),
            disabled = c.getInt(c.getColumnIndexOrThrow("disabled")) != 0,
            lastUsedMs = c.getLong(c.getColumnIndexOrThrow("last_used_ms")),
        )
    }

    companion object {
        @Volatile private var instance: SqliteSkillStore? = null

        fun shared(context: Context): SqliteSkillStore =
            instance ?: synchronized(this) {
                instance ?: SqliteSkillStore(SkillDatabase(context.applicationContext)).also { instance = it }
            }
    }
}
