package com.wangzan101.mika.cloud

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.wangzan101.mika.core.cloud.CloudFenceReceipt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Local v1 replay fence, not a command ACK, execution permit or record of Android side effects.
 *
 * A stop cannot wait on flash. Seal each server task ID *before* exposing its receipt or handing
 * a claim to the service. Only this process may consume a freshly queued ID once. On process loss
 * even a row whose STOP_REQUESTED write was interrupted denies re-admission; an old queue entry
 * requires reconciliation, never automatic resumption. No goals, credentials or UI data live here.
 */
internal class CloudStopFence(
    private val context: Context,
    private val scope: CoroutineScope,
    private val storageUnavailable: () -> Unit,
) {
    @Volatile private var restored = false
    @Volatile private var broken = false
    private var database: SQLiteDatabase? = null
    private val stopping = ConcurrentHashMap.newKeySet<String>()
    private val queued = linkedMapOf<String, Any>() // ephemeral identity epoch, never reconstructed
    private var lastClaim: Pair<String, Any>? = null // only to recognize a racing submit response

    val ready: Boolean get() = restored && !broken
    private val changed = MutableStateFlow(0L)
    val revision = changed.asStateFlow()

    /** Consulted at admission, retry and action boundaries; never acquires a disk lock. */
    fun blocks(taskId: String): Boolean = !ready || taskId in stopping

    /** Called on IO before polling. Seal legacy cached live IDs too; expiry is not a new grant. */
    fun restore(entries: List<CloudReceiptEntry>) {
        restored = write {
            // A crash can leave a dispatch between the pre-OS commit and post-read. Never
            // reinterpret this as rejection, a completed task, or an instruction to retry.
            execSQL("UPDATE legacy_navigation SET outcome='UNKNOWN' WHERE outcome='IN_FLIGHT'")
            entries.forEach { row ->
                if (row.inProgress || row.status == "CANCELLED") {
                    val key = digest(row.taskId)
                    if (phase(key) == null) insertFence(key, if (row.inProgress) SEALED else STOP_REQUESTED)
                }
            }
            true
        }
        changed.update { it + 1 }
    }

    /** Only v1 navigation, not v2 action tickets. A task seal is never recycled for retry. */
    enum class Movement { OPEN_SETTINGS, SETTINGS_LINK, SCROLL_UP, SCROLL_DOWN }

    fun reserveMovement(taskId: String, epoch: Any, movement: Movement, nonce: String): Boolean =
        !blocks(taskId) && write {
            val key = digest(taskId)
            if (lastClaim?.let { it.first == key && it.second === epoch } != true ||
                blocks(taskId) || phase(key) != SEALED) return@write false
            // A new, independently claimed read task is not a replay of an older stopped
            // task. Never mutate its old unknown row or let this same task dispatch again.
            val pending = rawQuery(
                "SELECT 1 FROM legacy_navigation WHERE task_hash=? AND outcome!='OBSERVED' LIMIT 1", arrayOf(key)
            ).use { it.moveToFirst() }
            if (pending) return@write false
            check(compileStatement("SELECT count(*) FROM legacy_navigation").use { it.simpleQueryForLong() } < MAX_MOVEMENTS)
            execSQL("INSERT INTO legacy_navigation(task_hash,nonce_hash,movement,outcome) VALUES(?,?,?,'IN_FLIGHT')",
                arrayOf(key, digest(nonce), movement.name))
            true
        }

    fun settleMovement(taskId: String, nonce: String, observed: Boolean): Boolean = write {
        val key = digest(taskId)
        val valid = observed && !blocks(taskId) && phase(key) == SEALED
        compileStatement("UPDATE legacy_navigation SET outcome=? WHERE task_hash=? AND nonce_hash=? AND outcome='IN_FLIGHT'").use {
            it.bindString(1, if (valid) "OBSERVED" else "UNKNOWN")
            it.bindString(2, key)
            it.bindString(3, digest(nonce))
            check(it.executeUpdateDelete() == 1)
        }
        valid
    }.also { changed.update { it + 1 } }

    /** Bind only a newly observed queued submission to its original in-memory session. */
    fun witness(taskId: String, epoch: Any, awaitingClaim: Boolean): Boolean = !blocks(taskId) && write {
        val key = digest(taskId)
        when (phase(key)) {
            null -> {
                insertFence(key, if (awaitingClaim) QUEUED else SEALED)
                if (awaitingClaim) {
                    queued[key] = epoch
                    // Losing a permit only closes admission. Persistent fences are never evicted.
                    if (queued.size > CloudReceiptHistory.LIMIT) queued.remove(queued.keys.first())
                }
                true
            }
            QUEUED -> queued[key] === epoch
            SEALED -> lastClaim?.let { it.first == key && it.second === epoch } == true
            else -> false
        }
    }

    /** Commit before publishing a ticket. A retry, another process or a later session cannot reuse it. */
    fun sealClaim(taskId: String, epoch: Any, previouslyVisible: Boolean, binding: String? = null): Boolean =
        !blocks(taskId) && write {
        val key = digest(taskId)
        val firstClaim = when (phase(key)) {
            null -> {
                insertFence(key, SEALED)
                !previouslyVisible // a legacy receipt outside the current startup cache is not new
            }
            QUEUED -> {
                val sameSession = queued.remove(key) === epoch
                setPhase(key, SEALED)
                sameSession
            }
            else -> false
        }
        if (firstClaim) {
            // A boot-bound evidence row must originate from this exact original
            // admission, never from a cached cancellation, late retry or reboot.
            if (binding != null) execSQL(
                "INSERT INTO admission_proofs(task_hash,binding_hash) VALUES(?,?)",
                arrayOf(key, binding)
            )
            lastClaim = key to epoch
        }
        firstClaim
    }

    /** The caller closes the active run first. Never synchronously open, hash or write on this path. */
    fun request(taskId: String) {
        if (broken || !stopping.add(taskId)) return
        scope.launch(Dispatchers.IO) {
            write {
                val key = digest(taskId)
                queued.remove(key)
                if (lastClaim?.first == key) lastClaim = null
                when (phase(key)) {
                    null -> insertFence(key, STOP_REQUESTED)
                    STOP_REQUESTED -> Unit
                    else -> setPhase(key, STOP_REQUESTED)
                }
                true
            }
            stopping.remove(taskId)
            changed.update { it + 1 }
        }
    }

    /**
     * Local readback of a committed admission block only. STOP_REQUESTED can also
     * come from restored cancellation history, so it is not a device action ACK,
     * proof of cancellation origin, proof of OS quiescence or proof of no effect.
     */
    internal data class Readback(val uncertainMovements: Int, val receiptStored: Boolean)

    // On IO only. A terminal STOP tombstone and the original claim's binding
    // must both exist in committed local storage before asking for a challenge.
    @Synchronized
    fun canProve(taskId: String, binding: String): Boolean {
        val db = database ?: return false
        if (!ready || taskId in stopping) return false
        return try {
            check(db.isOpen && !db.inTransaction())
            db.rawQuery("""SELECT 1 FROM admission_proofs AS a JOIN stop_fences AS f
                ON f.id_hash=a.task_hash WHERE f.phase='STOP_REQUESTED' AND a.task_hash=?
                AND a.binding_hash=? AND a.receipt_hash IS NULL""", arrayOf(digest(taskId), binding))
                .use { it.moveToFirst() }
        } catch (_: Exception) {
            markBroken()
            false
        }
    }

    fun recordProof(receipt: CloudFenceReceipt, binding: String): Boolean = write {
        val key = digest(receipt.taskId)
        if (phase(key) != STOP_REQUESTED) return@write false
        compileStatement("""UPDATE admission_proofs SET receipt_hash=?,lease_epoch=?,stop_epoch=?
            WHERE task_hash=? AND binding_hash=? AND receipt_hash IS NULL""").use {
            it.bindString(1, receipt.digest)
            it.bindLong(2, receipt.leaseEpoch)
            it.bindLong(3, receipt.stopEpoch)
            it.bindString(4, key)
            it.bindString(5, binding)
            it.executeUpdateDelete() == 1
        }
    }.also { if (it) changed.update { version -> version + 1 } }

    @Synchronized
    fun readback(taskId: String): Readback? {
        val db = database ?: return null
        if (!ready || taskId in stopping) return null
        return try {
            check(db.isOpen && !db.inTransaction())
            db.rawQuery("""
                SELECT (SELECT count(*) FROM legacy_navigation AS n
                         WHERE n.task_hash=f.id_hash AND n.outcome IN ('IN_FLIGHT','UNKNOWN')),
                       EXISTS(SELECT 1 FROM admission_proofs AS a WHERE a.task_hash=f.id_hash
                              AND a.receipt_hash IS NOT NULL AND a.lease_epoch>0 AND a.stop_epoch>0)
                  FROM stop_fences AS f WHERE f.id_hash=? AND f.phase='STOP_REQUESTED'
            """.trimIndent(), arrayOf(digest(taskId))).use {
                if (it.moveToFirst()) Readback(it.getInt(0), it.getInt(1) == 1) else null
            }
        } catch (_: Exception) {
            markBroken()
            null
        }
    }

    private fun markBroken() {
        broken = true
        queued.clear()
        lastClaim = null
        storageUnavailable()
    }

    // Server task IDs are unique across control_tasks. Never scope a deny by a rotating credential.
    private fun digest(taskId: String): String =
        MessageDigest.getInstance("SHA-256").digest("mika:stop:v1:$taskId".toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun SQLiteDatabase.phase(key: String): String? =
        rawQuery("SELECT phase FROM stop_fences WHERE id_hash=?", arrayOf(key)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    private fun SQLiteDatabase.insertFence(key: String, phase: String) {
        // Fail closed at capacity. Recycling even an old tombstone could revive an old claim.
        check(compileStatement("SELECT count(*) FROM stop_fences").use { it.simpleQueryForLong() } < MAX_FENCES)
        execSQL("INSERT INTO stop_fences(id_hash,phase) VALUES(?,?)", arrayOf(key, phase))
    }

    private fun SQLiteDatabase.setPhase(key: String, phase: String) {
        compileStatement("UPDATE stop_fences SET phase=? WHERE id_hash=?").use {
            it.bindString(1, phase)
            it.bindString(2, key)
            check(it.executeUpdateDelete() == 1)
        }
    }

    /** IO workers only. Never hold the cloud runtime monitor here; a commit error publishes nothing. */
    @Synchronized
    private fun write(body: SQLiteDatabase.() -> Boolean): Boolean {
        if (broken) return false
        try {
            val db = database ?: open().also { database = it }
            check(db.isOpen && !db.inTransaction())
            db.beginTransaction()
            return try {
                val result = db.body()
                db.setTransactionSuccessful()
                result
            } finally {
                db.endTransaction()
            }
        } catch (_: Exception) {
            markBroken()
            return false
        }
    }

    private fun open(): SQLiteDatabase {
        check(!context.isDeviceProtectedStorage)
        val dir = File(context.noBackupFilesDir, "cloud-stop-v1")
        val file = File(dir, "fences.db")
        val marker = context.getSharedPreferences("cloud-stop-provision", Context.MODE_PRIVATE)
        // A partial first provision or loss of either half is a recovery event, not an empty ledger.
        val fresh = !marker.getBoolean("created", false)
        if (fresh) check(dir.mkdir() && file.createNewFile())
        else check(dir.isDirectory && file.isFile && file.length() > 0)
        val params = SQLiteDatabase.OpenParams.Builder()
            .setOpenFlags(SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
            .setJournalMode("DELETE")
            .setSynchronousMode("EXTRA")
            .setErrorHandler { error("STOP fence storage unavailable") }
            .build()
        val db = SQLiteDatabase.openDatabase(file, params)
        try {
            db.rawQuery("PRAGMA journal_mode", null).use {
                check(it.moveToFirst() && it.getString(0).equals("delete", ignoreCase = true))
            }
            db.rawQuery("PRAGMA synchronous", null).use { check(it.moveToFirst() && it.getInt(0) == 3) }
            if (fresh) {
                db.beginTransaction()
                try {
                    db.execSQL("""CREATE TABLE stop_fences(
                        id_hash TEXT PRIMARY KEY NOT NULL CHECK(length(id_hash)=64 AND id_hash NOT GLOB '*[^a-f0-9]*'),
                        phase TEXT NOT NULL CHECK(phase IN ('QUEUED','SEALED','STOP_REQUESTED'))
                    )""")
                    db.version = 1
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            if (db.version == 1) {
                db.beginTransaction()
                try {
                    db.execSQL("""CREATE TABLE legacy_navigation(
                        task_hash TEXT NOT NULL CHECK(length(task_hash)=64 AND task_hash NOT GLOB '*[^a-f0-9]*'),
                        nonce_hash TEXT NOT NULL CHECK(length(nonce_hash)=64 AND nonce_hash NOT GLOB '*[^a-f0-9]*'),
                        movement TEXT NOT NULL CHECK(movement IN ('OPEN_SETTINGS','SETTINGS_LINK','SCROLL_UP','SCROLL_DOWN')),
                        outcome TEXT NOT NULL CHECK(outcome IN ('IN_FLIGHT','OBSERVED','UNKNOWN')),
                        PRIMARY KEY (task_hash,nonce_hash)
                    ) WITHOUT ROWID""")
                    db.version = 2
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            if (db.version == 2) {
                db.beginTransaction()
                try {
                    db.execSQL("""CREATE TABLE admission_proofs(
                        task_hash TEXT PRIMARY KEY NOT NULL CHECK(length(task_hash)=64 AND task_hash NOT GLOB '*[^a-f0-9]*'),
                        binding_hash TEXT NOT NULL CHECK(length(binding_hash)=64 AND binding_hash NOT GLOB '*[^a-f0-9]*'),
                        receipt_hash TEXT, lease_epoch INTEGER, stop_epoch INTEGER,
                        CHECK ((receipt_hash IS NULL AND lease_epoch IS NULL AND stop_epoch IS NULL)
                            OR (receipt_hash IS NOT NULL AND length(receipt_hash)=64 AND receipt_hash NOT GLOB '*[^a-f0-9]*'
                                AND lease_epoch IS NOT NULL AND lease_epoch>0 AND stop_epoch IS NOT NULL AND stop_epoch>0))
                    ) WITHOUT ROWID""")
                    db.version = 3
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            check(db.version == 3 && db.isDatabaseIntegrityOk())
            db.rawQuery("SELECT task_hash,binding_hash,receipt_hash,lease_epoch,stop_epoch FROM admission_proofs LIMIT 1",
                null).use { it.moveToFirst() }
            db.rawQuery("SELECT task_hash,nonce_hash,movement,outcome FROM legacy_navigation LIMIT 1", null).use { it.moveToFirst() }
            db.rawQuery("SELECT id_hash,phase FROM stop_fences LIMIT 1", null).use { it.moveToFirst() }
            if (fresh) check(marker.edit().putBoolean("created", true).commit())
            return db
        } catch (failure: Throwable) {
            db.close()
            throw failure
        }
    }

    companion object {
        private const val QUEUED = "QUEUED"
        private const val SEALED = "SEALED"
        private const val STOP_REQUESTED = "STOP_REQUESTED"
        private const val MAX_FENCES = 65_536L
        private const val MAX_MOVEMENTS = 65_536L
    }
}
