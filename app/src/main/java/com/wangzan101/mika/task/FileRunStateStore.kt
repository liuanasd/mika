package com.wangzan101.mika.task

import com.wangzan101.mika.core.run.RunId
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.InterruptionPoint
import com.wangzan101.mika.core.run.RunPhase
import com.wangzan101.mika.core.run.RunStore
import com.wangzan101.mika.core.run.StoredRun
import com.wangzan101.mika.core.run.interrupted
import com.wangzan101.mika.core.workspace.AtomicFiles
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import android.util.Log

/** App 私有目录里的运行账本；每次转阶段后原子替换，异常重启不会把半份 JSON 当成记录。 */
class FileRunStateStore internal constructor(
    private val file: File,
    private val reportFailure: (String) -> Unit,
) : RunStore {
    constructor(file: File) : this(file, { message -> Log.e("MikaRunStore", message) })

    private val records = linkedMapOf<RunId, StoredRun>()
    private var writable = true

    override val acceptsNewRuns: Boolean
        @Synchronized get() = writable && file.length() < ADMISSION_BYTES

    init {
        if (file.exists()) try {
            check(file.isFile && file.length() in 1L..MAX_BYTES)
            Json.parseToJsonElement(file.readText()).jsonArray.forEach { item ->
                val o = item.jsonObject
                val id = RunId(o.getValue("id").jsonPrimitive.content)
                check(id.value.isNotBlank() && id !in records)
                val phase = phase(o.getValue("phase").jsonPrimitive.content)
                val point = o["interruptionPoint"]?.jsonPrimitive?.contentOrNull?.let { InterruptionPoint.valueOf(it) }
                check(point == null || phase == RunPhase.Interrupted)
                records[id] = StoredRun(
                    id, o.getValue("threadId").jsonPrimitive.content, o.getValue("goal").jsonPrimitive.content,
                    phase,
                    o["reply"]?.jsonPrimitive?.contentOrNull, o["deliveryId"]?.jsonPrimitive?.contentOrNull,
                    o["roundInProgress"]?.jsonPrimitive?.content == "true",
                    o["triggerWindowKey"]?.jsonPrimitive?.contentOrNull,
                    o["runSucceeded"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull(),
                    channelPeer(o),
                    o["channelMessageId"]?.jsonPrimitive?.contentOrNull,
                    o["userText"]?.jsonPrimitive?.contentOrNull,
                    o["followUpId"]?.jsonPrimitive?.contentOrNull,
                    o["recordId"]?.jsonPrimitive?.contentOrNull,
                    if (phase == RunPhase.Interrupted) point ?: InterruptionPoint.Unknown else null,
                )
            }
        } catch (_: Exception) {
            // Do not leak JSON/parser excerpts, duplicate private files, or
            // silently resume an incoming message whose old record was lost.
            reportFailure("run ledger unavailable; new admissions blocked")
            writable = false
            records.clear()
        }
    }

    @Synchronized override fun save(record: StoredRun) {
        check(writable && (record.id in records || acceptsNewRuns)) { "run ledger unavailable" }
        val prior = records[record.id]
        if (prior == record) return
        // An old service callback racing onDestroy may not revive an
        // interrupted action or change it to Ended after a late local ACK.
        check(prior?.phase != RunPhase.Interrupted && prior?.phase != RunPhase.Ended) { "run ledger closed" }
        check(record.phase == RunPhase.Interrupted || record.interruptionPoint == null)
        commit(LinkedHashMap(records).apply { put(record.id, record) })
    }

    @Synchronized override fun interruptUnfinished(live: Set<RunId>): List<StoredRun> {
        if (!writable) return emptyList()
        val prior = records.values.filter { it.phase != RunPhase.Ended && it.phase != RunPhase.Interrupted && it.id !in live }
        if (prior.isEmpty()) return prior
        // Single replacement: a process death cannot publish a prefix of
        // the sweep or turn an N-record restart into N complete file writes.
        val next = LinkedHashMap(records)
        prior.forEach { next[it.id] = it.interrupted() }
        return try {
            commit(next)
            prior
        } catch (_: Exception) {
            // Keep the original on disk and block admissions. Do not crash
            // every launch or claim an interruption was made durable.
            reportFailure("could not persist interruption checkpoint")
            emptyList()
        }
    }

    private fun commit(next: LinkedHashMap<RunId, StoredRun>) {
        // Any failure, including serialization or fsync, closes admission
        // until a fresh process can inspect the on-disk ledger again.
        writable = false
        file.parentFile?.mkdirs()
        val json = JsonArray(next.values.map { r -> buildJsonObject {
            put("id", r.id.value); put("threadId", r.threadId); put("goal", r.goal)
            put("phase", code(r.phase)); put("reply", r.reply)
            put("deliveryId", r.deliveryId)
            put("roundInProgress", r.roundInProgress)
            put("triggerWindowKey", r.triggerWindowKey)
            put("runSucceeded", r.runSucceeded)
            r.channelPeer?.let { peer -> put("channelPeer", buildJsonObject {
                put("channelId", peer.channelId); put("peerId", peer.peerId); put("threadId", peer.threadId)
            }) }
            put("channelMessageId", r.channelMessageId)
            put("userText", r.userText)
            put("followUpId", r.followUpId)
            put("recordId", r.recordId)
            r.interruptionPoint?.let { put("interruptionPoint", it.name) }
        } }).toString().encodeToByteArray()
        check(json.size <= MAX_BYTES) { "run ledger full" }
        check(AtomicFiles.write(file, json, durable = true, move = AtomicFiles.Move.Rename)) { "run store rename failed" }
        records.clear()
        records.putAll(next)
        writable = true
    }

    @Synchronized override fun get(id: RunId): StoredRun? = records[id]
    @Synchronized override fun all(): List<StoredRun> = records.values.toList()

    private fun channelPeer(o: JsonObject): ChannelPeer? {
        val peer = o["channelPeer"]?.jsonObject ?: return null
        return ChannelPeer(peer.getValue("channelId").jsonPrimitive.content,
            peer.getValue("peerId").jsonPrimitive.content, peer.getValue("threadId").jsonPrimitive.content)
    }

    private fun code(phase: RunPhase): String = when (phase) {
        RunPhase.Queued -> "queued"
        RunPhase.Preparing -> "preparing"
        RunPhase.Running -> "running"
        is RunPhase.WaitingUser -> "waiting_user"
        is RunPhase.Parked -> "parked"
        is RunPhase.Paused -> "paused"
        RunPhase.Finishing -> "finishing"
        RunPhase.Aftercare -> "aftercare"
        RunPhase.Ended -> "ended"
        RunPhase.Interrupted -> "interrupted"
    }

    private fun phase(code: String): RunPhase = when (code) {
        "queued" -> RunPhase.Queued
        "preparing" -> RunPhase.Preparing
        "running" -> RunPhase.Running
        "waiting_user" -> RunPhase.WaitingUser()
        "parked" -> RunPhase.Parked("")
        "paused" -> RunPhase.Paused("")
        "finishing" -> RunPhase.Finishing
        "aftercare" -> RunPhase.Aftercare
        "ended" -> RunPhase.Ended
        "interrupted" -> RunPhase.Interrupted
        else -> error("unsupported run phase")
    }

    private companion object {
        // Keep room for closing the current run. Never trim dedupe evidence
        // automatically when a ledger reaches its admission threshold.
        const val ADMISSION_BYTES = 8L * 1024 * 1024
        const val MAX_BYTES = 2 * ADMISSION_BYTES
    }
}
