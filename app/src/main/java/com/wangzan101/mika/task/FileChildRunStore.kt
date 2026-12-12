package com.wangzan101.mika.task

import com.wangzan101.mika.core.run.ChildPhase
import com.wangzan101.mika.core.run.ChildRecord
import com.wangzan101.mika.core.run.ChildRunStore
import com.wangzan101.mika.core.workspace.AtomicFiles
import java.io.File
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

/** 子 Run 的独立账本；重启时进行中的子 Run 变成未知，绝不自动重跑或给用户单独投递。 */
class FileChildRunStore(private val file: File) : ChildRunStore {
    private var records = linkedMapOf<String, ChildRecord>()
    private var writable = true

    init {
        try {
            if (file.exists()) {
                check(file.isFile && file.length() in 1L..MAX_BYTES.toLong())
                val loaded = Json.decodeFromString<List<ChildRecord>>(file.readText())
                val recovered = linkedMapOf<String, ChildRecord>()
                for (record in loaded) {
                    check(record.id.isNotBlank() && record.parentId.isNotBlank() && record.id !in recovered)
                    recovered[record.id] = if (record.phase == ChildPhase.Running)
                        record.copy(phase = ChildPhase.Unknown) else record
                }
                records = recovered
                if (loaded.any { it.phase == ChildPhase.Running }) persist(recovered)
            }
        } catch (_: Exception) {
            // Preserve the only evidence file. A corrupt or oversized ledger
            // must not be replaced by a new empty execution history.
            writable = false
        }
    }

    @Synchronized override fun save(record: ChildRecord) {
        check(writable) { "child ledger needs reconciliation" }
        require(record.id.isNotBlank() && record.parentId.isNotBlank())
        val prior = records[record.id]
        if (prior == null) {
            check(record.phase == ChildPhase.Running)
        } else {
            check(prior.parentId == record.parentId && prior.phase == ChildPhase.Running &&
                record.phase != ChildPhase.Running) { "child already reserved or closed" }
        }
        val next = LinkedHashMap(records)
        next[record.id] = record
        writable = false
        persist(next)
        records = next
        writable = true
    }
    @Synchronized override fun get(id: String) = records[id]
    @Synchronized override fun all() = records.values.toList()

    private fun persist(next: Map<String, ChildRecord>) {
        val data = Json.encodeToString(next.values.toList()).encodeToByteArray()
        check(data.size <= MAX_BYTES) { "child ledger full" }
        file.parentFile?.mkdirs()
        val ok = AtomicFiles.write(file, data, durable = true, move = AtomicFiles.Move.Rename)
        check(ok) { "child run store rename failed" }
    }

    private companion object {
        const val MAX_BYTES = 4 * 1024 * 1024
    }
}
