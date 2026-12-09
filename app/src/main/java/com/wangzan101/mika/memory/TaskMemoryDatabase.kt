package com.wangzan101.mika.memory

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.wangzan101.mika.core.learn.memory.ActionLedgerState
import com.wangzan101.mika.settings.KeyCipher

/** Device-local task memory. This database is intentionally independent of the remote memory provider. */
internal class TaskMemoryDatabase(
    context: Context,
    private val cipher: KeyCipher,
) : SQLiteOpenHelper(context, "agent_task_memory.db", null, 1) {
    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        // A committed dispatch claim must survive a process crash or power loss.
        db.execSQL("PRAGMA synchronous=FULL")
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE app_map (
                app TEXT NOT NULL, app_version TEXT NOT NULL, page_sig TEXT NOT NULL,
                selector TEXT NOT NULL, successes INTEGER NOT NULL CHECK (successes > 0),
                failures INTEGER NOT NULL DEFAULT 0 CHECK (failures BETWEEN 0 AND 2),
                last_seen INTEGER NOT NULL,
                PRIMARY KEY (app, app_version, page_sig, selector)
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE action_ledger (
                idempotency_key TEXT PRIMARY KEY NOT NULL, run_id TEXT NOT NULL,
                action_type TEXT NOT NULL, target_digest TEXT NOT NULL,
                state TEXT NOT NULL CHECK (state IN ('PREPARED', 'IN_FLIGHT', 'CONFIRMED', 'UNKNOWN')),
                evidence_ref TEXT, updated_at INTEGER NOT NULL,
                CHECK (state <> 'CONFIRMED' OR (evidence_ref IS NOT NULL AND length(evidence_ref) > 0))
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TRIGGER ledger_state_machine BEFORE UPDATE ON action_ledger
            WHEN NOT (
                OLD.idempotency_key = NEW.idempotency_key AND OLD.run_id = NEW.run_id
                AND OLD.action_type = NEW.action_type AND OLD.target_digest = NEW.target_digest
                AND (
                    (OLD.state = 'PREPARED' AND NEW.state = 'IN_FLIGHT')
                    OR (OLD.state = 'IN_FLIGHT' AND NEW.state IN ('CONFIRMED', 'UNKNOWN'))
                )
            )
            BEGIN SELECT RAISE(ABORT, 'invalid action ledger transition'); END
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE user_pref (
                scope TEXT NOT NULL, pref_key TEXT NOT NULL, value_cipher BLOB NOT NULL,
                source TEXT NOT NULL, confidence REAL NOT NULL CHECK (confidence BETWEEN 0 AND 1),
                expires_at INTEGER,
                PRIMARY KEY (scope, pref_key)
            )
            """.trimIndent(),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("No migration from task memory database version $oldVersion to $newVersion")
    }

    data class MapKey(val app: String, val version: String, val pageSignature: String, val selector: String) {
        init {
            require(app.isNotBlank() && version.isNotBlank() && pageSignature.isNotBlank() && selector.isNotBlank())
        }
        fun args() = arrayOf(app, version, pageSignature, selector)
    }

    data class AppHint(val selector: String, val successes: Int, val failures: Int)

    /** Write only after independent verification of the whole task and this selector outcome. */
    fun recordSelectorSuccess(key: MapKey, verifiedTaskSuccess: Boolean, verifiedSelectorEffect: Boolean, now: Long) {
        if (!verifiedTaskSuccess || !verifiedSelectorEffect) return
        transaction {
            val current = query("app_map", arrayOf("successes"), MAP_WHERE, key.args(), null, null, null)
                .use { if (it.moveToFirst()) it.getInt(0) else null }
            val row = ContentValues().apply {
                put("app", key.app)
                put("app_version", key.version)
                put("page_sig", key.pageSignature)
                put("selector", key.selector)
                put("successes", if (current == Int.MAX_VALUE) current else (current ?: 0) + 1)
                put("failures", 0)
                put("last_seen", now)
            }
            insertWithOnConflict("app_map", null, row, SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) }
        }
    }

    /** Only verified stale evidence reduces confidence; a failed task alone proves nothing. */
    fun recordSelectorFailure(key: MapKey, verifiedStale: Boolean, now: Long) {
        if (!verifiedStale) return
        transaction {
            execSQL("UPDATE app_map SET failures = failures + 1, last_seen = ? WHERE $MAP_WHERE AND failures < 2",
                arrayOf<Any>(now, *key.args()))
            delete("app_map", "$MAP_WHERE AND failures >= 2", key.args())
        }
    }

    fun appHints(app: String, version: String, pageSignature: String): List<AppHint> =
        readableDatabase.query(
            "app_map", arrayOf("selector", "successes", "failures"),
            "app = ? AND app_version = ? AND page_sig = ? AND failures < 2",
            arrayOf(app, version, pageSignature), null, null,
            "successes DESC, failures ASC, selector ASC", "16",
        ).use { rows -> buildList { while (rows.moveToNext()) add(AppHint(rows.getString(0), rows.getInt(1), rows.getInt(2))) } }

    /** Historical verified selectors are advisory only; they must be resolved on the current page. */
    fun startupSelectors(app: String, version: String): List<String> = readableDatabase.rawQuery(
        "SELECT selector FROM app_map WHERE app = ? AND app_version = ? AND failures < 2 " +
            "GROUP BY selector ORDER BY SUM(successes) DESC, SUM(failures) ASC, selector ASC LIMIT 3",
        arrayOf(app, version),
    ).use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } }

    /**
     * Replace only the derived subset, including forgotten entries. Encrypt before the transaction;
     * an unavailable key leaves the previous rows untouched and the caller skips their injection.
     */
    fun replaceProjectedPreferences(scope: String, ordered: List<String>) {
        require(OPAQUE.matches(scope))
        if (ordered == readPreferences(scope, 0L, PROJECTION_SOURCE)) return
        val encrypted = ordered.map { cipher.encrypt(it.toByteArray(Charsets.UTF_8)) }
        transaction {
            delete("user_pref", "scope = ? AND source = ?", arrayOf(scope, PROJECTION_SOURCE))
            encrypted.forEachIndexed { index, value ->
                val row = ContentValues().apply {
                    put("scope", scope)
                    put("pref_key", "$PROJECTION_SOURCE:${index.toString().padStart(2, '0')}")
                    put("value_cipher", value)
                    put("source", PROJECTION_SOURCE)
                    put("confidence", 1.0)
                }
                insertOrThrow("user_pref", null, row)
            }
        }
    }

    /** The caller derives the opaque idempotency key from the logical action, not the individual retry. */
    fun prepareAction(key: String, runId: String, kind: String, targetDigest: String, now: Long): Boolean {
        require(DIGEST.matches(key) && DIGEST.matches(targetDigest))
        require(OPAQUE.matches(runId) && OPAQUE.matches(kind))
        return transaction {
            val row = ContentValues().apply {
                put("idempotency_key", key)
                put("run_id", runId)
                put("action_type", kind)
                put("target_digest", targetDigest)
                put("state", ActionLedgerState.PREPARED.name)
                put("updated_at", now)
            }
            insertWithOnConflict("action_ledger", null, row, SQLiteDatabase.CONFLICT_IGNORE) != -1L
        }
    }

    /** True is a single dispatch permit; only the owning run can acquire it. Commit before sending. */
    fun claimAction(key: String, runId: String, now: Long): Boolean =
        advance(key, runId, ActionLedgerState.PREPARED, ActionLedgerState.IN_FLIGHT, null, now)

    fun finishAction(key: String, runId: String, evidenceDigest: String?, now: Long): Boolean {
        require(evidenceDigest == null || DIGEST.matches(evidenceDigest))
        val state = if (evidenceDigest == null) ActionLedgerState.UNKNOWN else ActionLedgerState.CONFIRMED
        return advance(key, runId, ActionLedgerState.IN_FLIGHT, state, evidenceDigest, now)
    }

    /** For a proven abandoned run only; a disconnect alone does not prove the effect did not happen. */
    fun recoverAbandonedActions(runId: String, now: Long): Int = transaction {
        update("action_ledger", ContentValues().apply {
            put("state", ActionLedgerState.UNKNOWN.name)
            put("updated_at", now)
        }, "run_id = ? AND state = 'IN_FLIGHT'", arrayOf(runId))
    }

    private fun advance(
        key: String, runId: String, from: ActionLedgerState, to: ActionLedgerState, evidence: String?, now: Long,
    ): Boolean = transaction {
        check(from.mayAdvanceTo(to))
        update("action_ledger", ContentValues().apply {
            put("state", to.name)
            put("evidence_ref", evidence)
            put("updated_at", now)
        }, "idempotency_key = ? AND run_id = ? AND state = ?", arrayOf(key, runId, from.name)) == 1
    }

    fun putPreference(scope: String, key: String, value: String, source: String, confidence: Double, expiresAt: Long?) {
        require(OPAQUE.matches(scope) && OPAQUE.matches(key) && OPAQUE.matches(source))
        require(confidence in 0.0..1.0 && value.isNotBlank() && value.toByteArray(Charsets.UTF_8).size <= 4_096)
        val row = ContentValues().apply {
            put("scope", scope)
            put("pref_key", key)
            put("value_cipher", cipher.encrypt(value.toByteArray(Charsets.UTF_8)))
            put("source", source)
            put("confidence", confidence)
            put("expires_at", expiresAt)
        }
        check(writableDatabase.insertWithOnConflict("user_pref", null, row, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
    }

    fun scopedPreferences(scope: String, now: Long): List<String> = readPreferences(scope, now, null)

    private fun readPreferences(scope: String, now: Long, source: String?): List<String> {
        val filter = if (source == null) "" else " AND source = ?"
        val args = listOfNotNull(scope, now.toString(), source).toTypedArray()
        return readableDatabase.query(
            "user_pref", arrayOf("value_cipher"), "scope = ? AND (expires_at IS NULL OR expires_at > ?)$filter",
            args, null, null, "confidence DESC, pref_key ASC", "16",
        ).use { rows -> buildList { while (rows.moveToNext()) add(cipher.decrypt(rows.getBlob(0)).toString(Charsets.UTF_8)) } }
    }

    /** Clear learned data. Keep opaque safety ledger tombstones so clearing memory cannot cause a replay. */
    fun clearLearnedData() = transaction {
        delete("app_map", null, null)
        delete("user_pref", null, null)
    }

    private fun <T> transaction(body: SQLiteDatabase.() -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val result = db.body()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    private companion object {
        const val PROJECTION_SOURCE = "memory_projection"
        const val MAP_WHERE = "app = ? AND app_version = ? AND page_sig = ? AND selector = ?"
        val DIGEST = Regex("[0-9a-f]{64}")
        val OPAQUE = Regex("[A-Za-z0-9_.:-]{1,128}")
    }
}
