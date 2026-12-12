package com.wangzan101.mika.task

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.wangzan101.mika.core.controlcontract.ControlContract
import com.wangzan101.mika.core.controlcontract.ControlContract.Action
import com.wangzan101.mika.core.controlcontract.ControlContract.Proof
import java.io.Closeable
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/**
 * B06 storage primitive, NOT a dispatcher, permit issuer or verifier. One private device-wide file,
 * not one per account/boot. Call off the main thread, under the trusted arbiter's single-writer
 * ownership; freeze new actions in memory BEFORE waiting for any I/O on stop or storage failure.
 * The host must fence prior owners before recovery, pin the store ID and a durable lower bound
 * outside this file, and refuse re-provisioning on loss/rollback. No automatic repair or eviction.
 * Never derive these records from model input. No text, coordinates, account IDs or task bodies.
 */
internal class LocalActionJournal private constructor(
    private val db: SQLiteDatabase,
    private val storeId: UUID,
    private val verifier: Verifier,
) : Closeable {
    /** Random, stable action ID + bound digest, both opaque. Matching is not authorization. */
    class Key private constructor(val id: String, val binding: String) {
        companion object {
            // permitDigest binds the command/step, approved target reference, geometry and expiry;
            // only digest opaque references, never secrets, field contents or page text.
            fun bind(actionId: UUID, fence: ControlContract.Fence, permitDigest: String): Key {
                require(fence.valid() && actionId.version() == 4 && actionId.variant() == 2)
                require(HEX.matches(permitDigest))
                // NUL cannot occur in any validated component; use an explicit canonical order.
                val canonical = with(fence) {
                    listOf("mika.action.v1", actionId, tenantId, deviceId, taskId, bootId,
                        serviceEpoch, leaseEpoch, taskRevision, authEpoch, stopEpoch, policyEpoch,
                        inferenceEpoch, privacyEpoch, observationId, scopeDigest, permitDigest)
                        .joinToString("\u0000")
                }
                val bytes = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray())
                val alphabet = "0123456789abcdef"
                val digest = buildString(64) {
                    for (byte in bytes) {
                        append(alphabet[(byte.toInt() ushr 4) and 15])
                        append(alphabet[byte.toInt() and 15])
                    }
                }
                return Key(actionId.toString(), digest)
            }

            internal fun stored(id: String, binding: String): Key {
                // Never repeat malformed stored values in exception messages.
                check(ACTION_ID.matches(id))
                check(HEX.matches(binding))
                return Key(id, binding)
            }
        }
    }

    class Entry(val key: Key, val state: Action)
    class Snapshot(val revision: Long, val pending: Entry?) {
        // UNKNOWN is classified for STOP, but still blocks even a different tenant/task.
        val allClassified get() = pending == null || pending.state == Action.UNKNOWN
        val unresolved get() = pending != null
    }

    enum class Marker { FIRST_COMMIT, DUPLICATE, CONFLICT, BLOCKED }
    enum class Effect { PRESENT, ABSENT }
    class Evidence(val key: Key, val effect: Effect, val referenceDigest: String)
    fun interface Verifier {
        // Trusted, independent postcondition check bound to this exact original action.
        // A callback, timeout, user cancellation or model assertion is NOT evidence.
        fun inspect(key: Key): Evidence?
    }

    @Volatile private var failed = false

    /** Distinct commits. Only FIRST_COMMIT can be considered by the host, never a replay.
     * The host still must recheck the live permit, stop and privacy fences immediately before
     * handing off once. A failed/ambiguous handoff after the marker is never NOT_DISPATCHED. */
    @Synchronized
    fun recordBeforeHandoff(key: Key): Marker {
        val blocked = transaction {
            val existing = find(key.id)
            when {
                existing != null -> if (existing.key.binding == key.binding) Marker.DUPLICATE else Marker.CONFLICT
                pending() != null -> Marker.BLOCKED
                scalar("SELECT count(*) FROM actions") >= MAX_RECORDS -> Marker.BLOCKED
                else -> {
                    execSQL("INSERT INTO actions(id,binding,state) VALUES(?,?,'PREPARED')",
                        arrayOf(key.id, key.binding))
                    bump()
                    null
                }
            }
        }
        if (blocked != null) return blocked
        return transaction {
            advance(Entry(key, Action.PREPARED), Action.POSSIBLY_DISPATCHED, Proof.DURABLE_DISPATCH_MARKER)
            Marker.FIRST_COMMIT
        }
    }

    @Synchronized
    fun snapshot(): Snapshot = transaction { Snapshot(revision(), pending()) }

    /** Called once the local arbiter has fenced the previous owner (including on cold start).
     * PREPARED cannot have yielded FIRST_COMMIT. Never reuse the retired ID. */
    @Synchronized
    fun classifyAfterFence(): Snapshot = transaction {
        val row = pending()
        when (row?.state) {
            Action.PREPARED -> advance(row, Action.NOT_DISPATCHED, Proof.PROVEN_NOT_DISPATCHED)
            Action.POSSIBLY_DISPATCHED -> advance(row, Action.UNKNOWN, Proof.UNCLASSIFIED)
            else -> Unit
        }
        Snapshot(revision(), pending())
    }

    /** No callback runs inside a transaction. Record uncertainty before attempting inspection,
     * so verifier failure/absence leaves UNKNOWN. A stale or unrelated proof cannot free the slot. */
    fun reconcile(key: Key): Action {
        val state = transaction {
            val row = checkNotNull(find(key.id))
            check(row.key.binding == key.binding)
            if (row.state == Action.POSSIBLY_DISPATCHED) {
                advance(row, Action.UNKNOWN, Proof.UNCLASSIFIED)
                Action.UNKNOWN
            } else row.state
        }
        if (state != Action.UNKNOWN) return state
        val evidence = verifier.inspect(key) ?: return Action.UNKNOWN
        if (evidence.key.id != key.id || evidence.key.binding != key.binding ||
            !HEX.matches(evidence.referenceDigest)) return Action.UNKNOWN
        return transaction {
            val row = checkNotNull(find(key.id))
            check(row.key.binding == key.binding)
            if (row.state != Action.UNKNOWN) return@transaction row.state
            val (next, proof) = when (evidence.effect) {
                Effect.PRESENT -> Action.VERIFIED_EFFECT to Proof.EVIDENCE_EFFECT
                Effect.ABSENT -> Action.VERIFIED_NO_EFFECT to Proof.EVIDENCE_NO_EFFECT
            }
            advance(row, next, proof, evidence.referenceDigest)
            next
        }
    }

    private fun SQLiteDatabase.find(id: String): Entry? = read("id=?", arrayOf(id))

    private fun SQLiteDatabase.pending(): Entry? =
        read("state IN ('PREPARED','POSSIBLY_DISPATCHED','UNKNOWN')", null)

    private fun SQLiteDatabase.read(where: String, args: Array<String>?): Entry? =
        rawQuery("SELECT id,binding,state FROM actions WHERE $where LIMIT 2", args).use { c ->
            if (!c.moveToFirst()) return@use null
            val row = c.entry()
            check(!c.moveToNext())
            row
        }

    private fun Cursor.entry(): Entry {
        check(getType(0) == Cursor.FIELD_TYPE_STRING && getType(1) == Cursor.FIELD_TYPE_STRING &&
            getType(2) == Cursor.FIELD_TYPE_STRING)
        val storedState = getString(2)
        val state = checkNotNull(Action.entries.firstOrNull { it.name == storedState })
        return Entry(Key.stored(getString(0), getString(1)), state)
    }

    /**
     * SQLite integrity_check covers file structure, not lost tombstones or a missing UNKNOWN.
     * In this v1 file there are no deletions and exactly one revision bump per transition.
     * Check every retained record in the same transaction as the owner/watermark. Do not
     * repair or classify on open: only the exclusive host can fence a previous owner.
     * This consistency check does not authenticate a snapshot or replace an external pin.
     */
    private fun verifyStoredHistory(minimumRevision: Long) = transaction {
        check(scalar("SELECT count(*) FROM meta") == 1L)
        val recorded = revision()
        check(recorded >= minimumRevision)
        val count = scalar("SELECT count(*) FROM actions")
        check(count in 0L..MAX_RECORDS)
        var seen = 0L
        var expected = 0L
        var unresolved = false
        rawQuery("SELECT id,binding,state,evidence FROM actions", null).use { c ->
            while (c.moveToNext()) {
                val state = c.entry().state
                if (state == Action.PREPARED || state == Action.POSSIBLY_DISPATCHED || state == Action.UNKNOWN) {
                    check(!unresolved)
                    unresolved = true
                }
                if (state == Action.VERIFIED_EFFECT || state == Action.VERIFIED_NO_EFFECT) {
                    check(c.getType(3) == Cursor.FIELD_TYPE_STRING && HEX.matches(c.getString(3)))
                } else check(c.isNull(3))
                expected += when (state) {
                    Action.PREPARED -> 1L
                    Action.NOT_DISPATCHED, Action.POSSIBLY_DISPATCHED -> 2L
                    Action.UNKNOWN -> 3L
                    // v1 reconcile() always records UNKNOWN before examining evidence.
                    Action.VERIFIED_EFFECT, Action.VERIFIED_NO_EFFECT -> 4L
                }
                seen++
            }
        }
        check(seen == count && expected == recorded)
    }

    private fun SQLiteDatabase.advance(row: Entry, next: Action, proof: Proof, evidence: String? = null) {
        check(ControlContract.canAdvanceAction(row.state, next, proof))
        compileStatement("UPDATE actions SET state=?, evidence=? WHERE id=? AND binding=? AND state=?").use {
            it.bindString(1, next.name)
            if (evidence == null) it.bindNull(2) else it.bindString(2, evidence)
            it.bindString(3, row.key.id)
            it.bindString(4, row.key.binding)
            it.bindString(5, row.state.name)
            check(it.executeUpdateDelete() == 1)
        }
        bump()
    }

    private fun SQLiteDatabase.scalar(sql: String): Long = compileStatement(sql).use { it.simpleQueryForLong() }

    private fun SQLiteDatabase.revision(): Long =
        compileStatement("SELECT revision FROM meta WHERE slot=1 AND owner=? AND typeof(revision)='integer'").use {
            it.bindString(1, storeId.toString())
            it.simpleQueryForLong().also { value -> check(value in 0..ControlContract.MAX_COUNTER) }
        }

    private fun SQLiteDatabase.bump() {
        check(revision() < ControlContract.MAX_COUNTER)
        compileStatement("UPDATE meta SET revision=revision+1 WHERE slot=1").use {
            check(it.executeUpdateDelete() == 1)
        }
    }

    @Synchronized
    private fun <T> transaction(body: SQLiteDatabase.() -> T): T {
        check(!failed && db.isOpen)
        try {
            check(!db.inTransaction()) // A nested transaction cannot promise durable publication.
            db.beginTransaction()
            try {
                val result = db.body()
                db.setTransactionSuccessful()
                return result
            } finally {
                db.endTransaction() // Any commit error prevents delivery of FIRST_COMMIT.
            }
        } catch (failure: Throwable) {
            failed = true
            throw failure
        }
    }

    @Synchronized
    override fun close() {
        failed = true
        db.close()
    }

    companion object {
        private const val MAX_RECORDS = 32_768L // Halt at capacity; no unsafe tombstone recycling.
        private val ACTION_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
        private val HEX = Regex("[0-9a-f]{64}")

        /** Only for a verified first pairing with no prior journal. Never a fallback for open(). */
        fun provision(context: Context, storeId: UUID, verifier: Verifier): LocalActionJournal =
            connect(context, storeId, verifier, true, 0L)

        fun open(context: Context, storeId: UUID, minimumRevision: Long, verifier: Verifier): LocalActionJournal =
            connect(context, storeId, verifier, false, minimumRevision)

        private fun connect(
            context: Context, storeId: UUID, verifier: Verifier, fresh: Boolean, minimumRevision: Long,
        ): LocalActionJournal {
            require(minimumRevision in 0..ControlContract.MAX_COUNTER)
            require(storeId.version() == 4 && storeId.variant() == 2)
            check(!context.isDeviceProtectedStorage) // No second ledger in direct-boot storage.
            val file = File(context.noBackupFilesDir, "mika-action-journal-v1.db")
            if (fresh) check(file.createNewFile()) else check(file.isFile && file.length() > 0)
            val params = SQLiteDatabase.OpenParams.Builder()
                .setOpenFlags(SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
                .setJournalMode("DELETE")
                .setSynchronousMode("EXTRA")
                .setErrorHandler { error("Action journal corrupt; recovery required") }
                .build()
            val db = SQLiteDatabase.openDatabase(file, params)
            val journal = LocalActionJournal(db, storeId, verifier)
            try {
                db.rawQuery("PRAGMA journal_mode", null).use {
                    check(it.moveToFirst() && it.getString(0).equals("delete", ignoreCase = true))
                }
                db.rawQuery("PRAGMA synchronous", null).use { check(it.moveToFirst() && it.getInt(0) == 3) }
                if (fresh) journal.transaction {
                    execSQL("CREATE TABLE meta(slot INTEGER PRIMARY KEY CHECK(slot=1), owner TEXT NOT NULL, revision INTEGER NOT NULL)")
                    execSQL("INSERT INTO meta VALUES(1,?,0)", arrayOf(storeId.toString()))
                    execSQL("""CREATE TABLE actions(
                        id TEXT PRIMARY KEY NOT NULL, binding TEXT NOT NULL,
                        state TEXT NOT NULL CHECK(state IN ('PREPARED','POSSIBLY_DISPATCHED','UNKNOWN',
                            'NOT_DISPATCHED','VERIFIED_EFFECT','VERIFIED_NO_EFFECT')),
                        evidence TEXT,
                        CHECK((state IN ('VERIFIED_EFFECT','VERIFIED_NO_EFFECT')) = (evidence IS NOT NULL))
                    )""")
                    execSQL("CREATE INDEX actions_by_state ON actions(state)")
                    version = 1
                }
                check(db.version == 1 && db.isDatabaseIntegrityOk())
                journal.verifyStoredHistory(minimumRevision)
                return journal
            } catch (failure: Throwable) {
                journal.close()
                throw failure
            }
        }
    }
}
