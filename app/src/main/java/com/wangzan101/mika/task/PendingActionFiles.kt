package com.wangzan101.mika.task

import android.util.AtomicFile
import com.wangzan101.mika.core.safety.gate.PendingAction
import com.wangzan101.mika.core.safety.gate.PendingActionStatus
import com.wangzan101.mika.core.safety.gate.PendingActionStore
import java.io.File
import java.io.FileNotFoundException

/** Private durable journal. A restart cannot rehydrate or replay a pending tool payload. */
internal class PendingActionFiles(private val dir: File) : PendingActionStore {
    override fun putIf(id: String, expected: PendingActionStatus?, value: PendingAction): Boolean = synchronized(lock) {
        require(id == value.id && UUID_FORMAT.matches(id))
        require(value.runId.isNotBlank() && value.runId.length <= 160 && value.runId.none(Char::isWhitespace))
        require(SHA.matches(value.actionDigest) && (value.beforeSig == null || SHA.matches(value.beforeSig.orEmpty())))
        if (!dir.isDirectory) check(dir.mkdirs() || dir.isDirectory)
        val base = File(dir, id)
        val file = AtomicFile(base)
        val state = try { file.openRead().bufferedReader().use { PendingActionStatus.valueOf(it.readLine()) } }
        catch (e: FileNotFoundException) {
            if (base.exists()) throw e
            null
        }
        if (state != expected) return@synchronized false
        val body = listOf(value.status.name, value.runId, value.step.toString(), value.actionDigest,
            value.beforeSig.orEmpty(), value.reason.name, value.expiresAt.toString()).joinToString("\n")
        val stream = file.startWrite()
        try {
            stream.write(body.toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
        // AtomicFile may report a sync/rename failure only through logging; never grant on an unverified write.
        check(file.openRead().bufferedReader().use { it.readText() } == body)
        true
    }

    companion object {
        private val lock = Any()
        private val UUID_FORMAT = Regex("[a-f0-9-]{36}")
        private val SHA = Regex("[a-f0-9]{64}")
    }
}
