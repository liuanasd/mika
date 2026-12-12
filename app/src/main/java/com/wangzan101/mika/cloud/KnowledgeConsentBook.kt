package com.wangzan101.mika.cloud

import android.content.Context
import android.util.AtomicFile
import com.wangzan101.mika.core.cloud.CloudTaskReceipt
import com.wangzan101.mika.core.cloud.GeneralExploreBoundary
import com.wangzan101.mika.core.cloud.KnowledgePurpose
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Receipt history, never local execution/collection authority. No nonce, signature,
 * raw device identifier, prompt, credential, page or trajectory belongs here. The
 * original 50-row dashboard cache is not an acceptable withdrawal index.
 */
internal class KnowledgeConsentBook(private val app: Context) {
    enum class State { UNCONFIRMED, ACCEPTED, REVOKE_PENDING, REVOKED }

    @Serializable internal data class Row(
        val scope: String, val task: String, val purpose: String, val decision: String,
        val state: State, val epoch: Long, val expiresAt: Long,
        // V1 history has neither field. Keep it withdrawable without inventing a version.
        val appPackage: String = GeneralExploreBoundary.SETTINGS, val targetVersion: String? = null,
    ) {
        fun valid(): Boolean = digest.matches(scope) && CloudTaskReceipt.ID.matches(task) &&
            KnowledgePurpose.entries.any { it.name == purpose } && identifier.matches(decision) &&
            (if (targetVersion == null) appPackage == GeneralExploreBoundary.SETTINGS
                else appPackage.length in 3..160 && targetPackage.matches(appPackage) &&
                    !appPackage.startsWith("com.wangzan101.mika") &&
                    targetVersion.toLongOrNull()?.let { it > 0 && it.toString() == targetVersion } == true) &&
            epoch >= 0 && expiresAt in 0L..253402300799L &&
            (state == State.REVOKE_PENDING || state == State.REVOKED && expiresAt == 0L && epoch > 0L ||
                (state == State.UNCONFIRMED || state == State.ACCEPTED) && expiresAt > 0 && epoch > 0)
    }

    private val file by lazy { AtomicFile(File(app.noBackupFilesDir, "mika-task-consents-v1.json")) }
    // Loss of a previously written locator must not be mistaken for a fresh
    // scope with nothing to withdraw. Not a defense against clearing all app data.
    private val marker by lazy { app.getSharedPreferences("task-consent-book", Context.MODE_PRIVATE) }
    private val changed = MutableStateFlow(0L)
    val revision = changed.asStateFlow()

    @Synchronized private fun read(): List<Row> {
        check(!app.isDeviceProtectedStorage)
        val input = try { file.openRead() } catch (e: FileNotFoundException) {
            if (marker.getBoolean("written", false) || file.baseFile.exists() ||
                File(file.baseFile.path + ".bak").exists() || File(file.baseFile.path + ".new").exists()) throw e
            return emptyList()
        }
        val body = input.use {
            val length = it.channel.size()
            check(length in 2L..MAX_BYTES)
            it.readBytes().also { data -> check(data.size.toLong() == length) }.decodeToString(throwOnInvalidSequence = true)
        }
        return Json.decodeFromString<List<Row>>(body).also { rows ->
            check(rows.size <= MAX_ROWS && rows.all { it.valid() })
            check(rows.distinctBy { Triple(it.scope, it.task, it.purpose) }.size == rows.size)
        }
    }

    suspend fun readFor(scope: String, task: String? = null): List<Row>? = withContext(Dispatchers.IO) {
        runCatching { read().filter { it.scope == scope && (task == null || it.task == task) } }.getOrNull()
    }

    // Serialized write + readback. Never silently drop a pending withdrawal to make room.
    @Synchronized private fun save(row: Row) {
        require(row.valid())
        val old = read()
        val previous = old.singleOrNull { it.scope == row.scope && it.task == row.task && it.purpose == row.purpose }
        if (previous != null) check(previous.appPackage == row.appPackage && previous.targetVersion == row.targetVersion)
        when (row.state) {
            State.UNCONFIRMED -> check(previous == null)
            State.ACCEPTED -> check(previous == row.copy(state = State.UNCONFIRMED))
            State.REVOKE_PENDING -> check(previous != null && previous.state != State.REVOKED &&
                row.expiresAt == previous.expiresAt && row.epoch == previous.epoch)
            State.REVOKED -> check(previous?.state == State.REVOKE_PENDING && row.decision == previous.decision &&
                row.epoch >= previous.epoch)
        }
        val next = listOf(row) + old.filterNot { it == previous }
        require(next.size <= MAX_ROWS)
        val bytes = Json.encodeToString(next).encodeToByteArray()
        require(bytes.size <= MAX_BYTES)
        val out = file.startWrite()
        try {
            out.write(bytes)
            out.fd.sync()
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
        check(read() == next)
        if (!marker.getBoolean("written", false)) check(marker.edit().putBoolean("written", true).commit())
        changed.value++
    }

    suspend fun write(row: Row) = withContext(Dispatchers.IO) { save(row) }

    private companion object {
        val digest = Regex("[a-f0-9]{64}")
        val identifier = Regex("[a-f0-9]{32}")
        val targetPackage = Regex("""[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+""")
        const val MAX_BYTES = 1024L * 1024L
        const val MAX_ROWS = 2048
    }
}
