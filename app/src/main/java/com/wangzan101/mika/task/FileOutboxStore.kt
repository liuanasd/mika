package com.wangzan101.mika.task

import com.wangzan101.mika.R
import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.i18n.tr
import android.util.Log
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.DeliveryRecord
import com.wangzan101.mika.core.run.DeliveryState
import com.wangzan101.mika.core.run.OutboxStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

/** 送达账本持久化；Attempting 在进程重启后是结果不明，不能自动重发。 */
class FileOutboxStore(private val file: File) : OutboxStore {
    private val records = linkedMapOf<String, DeliveryRecord>()
    private var writable = true
    override val available: Boolean @Synchronized get() = writable

    init {
        if (file.exists()) try {
            check(file.isFile && file.length() in 1L..MAX_BYTES.toLong())
            Json.parseToJsonElement(file.readText()).jsonArray.forEach { item ->
                val o = item.jsonObject
                val id = o.getValue("id").jsonPrimitive.content
                check(id.isNotBlank() && id !in records)
                val threadId = o.getValue("threadId").jsonPrimitive.content
                val peer = ChannelPeer(o.getValue("channelId").jsonPrimitive.content,
                    o.getValue("peerId").jsonPrimitive.content, threadId)
                val text = o["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val delivery: Delivery = when (o.getValue("kind").jsonPrimitive.content) {
                    "ask" -> Delivery.Ask(id, threadId, o.getValue("askId").jsonPrimitive.content,
                        Delivery.Ask.Kind.valueOf(o.getValue("askKind").jsonPrimitive.content), text)
                    "result" -> Delivery.Result(id, threadId, text,
                        o["restored"]?.jsonPrimitive?.content == "true", o["title"]?.jsonPrimitive?.contentOrNull ?: tr(R.string.notif_result_title))
                    "progress" -> Delivery.Progress(id, threadId, text)
                    "image" -> Delivery.Image(id, threadId, o.getValue("uri").jsonPrimitive.content,
                        o.getValue("name").jsonPrimitive.content, o.getValue("size").jsonPrimitive.content.toLong(),
                        o["sha256"]?.jsonPrimitive?.contentOrNull)
                    "notice" -> Delivery.Notice(id, threadId, text)
                    else -> error("unknown receipt type")
                }
                val state = DeliveryState.valueOf(o.getValue("state").jsonPrimitive.content)
                records[id] = DeliveryRecord(peer, delivery,
                    if (state == DeliveryState.Attempting || state == DeliveryState.Pending) DeliveryState.Uncertain else state)
            }
        } catch (_: Exception) {
            // Parser diagnostics can contain message bodies. Preserve the
            // original, but don't duplicate it or allow missing dedupe state
            // to become authority to send again.
            Log.e("MikaOutbox", "outbox unavailable; delivery blocked pending reconciliation")
            writable = false
            records.clear()
        }
    }

    @Synchronized override fun get(id: String): DeliveryRecord? = records[id]
    @Synchronized override fun all(): List<DeliveryRecord> = records.values.toList()

    @Synchronized override fun save(record: DeliveryRecord) = saveAll(listOf(record))

    @Synchronized override fun saveAll(records: List<DeliveryRecord>) {
        if (records.isEmpty()) return
        check(writable) { "delivery ledger needs reconciliation" }
        require(records.map { it.delivery.id }.distinct().size == records.size)
        val next = LinkedHashMap(this.records)
        for (record in records) {
            val id = record.delivery.id
            require(id.isNotBlank() && record.peer.threadId == record.delivery.threadId)
            val old = next[id]
            if (old == record) continue
            check(old == null || old.peer == record.peer && old.delivery == record.delivery)
            check(when (old?.state) {
                null -> record.state == DeliveryState.Pending
                DeliveryState.Pending -> record.state == DeliveryState.Attempting ||
                    record.state == DeliveryState.Failed || record.state == DeliveryState.Uncertain
                DeliveryState.Attempting -> record.state == DeliveryState.Delivered ||
                    record.state == DeliveryState.Failed || record.state == DeliveryState.Uncertain
                else -> false
            }) { "delivery receipt is closed" }
            next[id] = record
        }
        // Any error after this point leaves persistence uncertain, including a late rename failure.
        writable = false
        file.parentFile?.mkdirs()
        val json = JsonArray(next.values.map { r -> buildJsonObject {
            val d = r.delivery
            put("id", d.id); put("threadId", d.threadId)
            put("channelId", r.peer.channelId); put("peerId", r.peer.peerId)
            put("state", r.state.name)
            when (d) {
                is Delivery.Ask -> {
                    put("kind", "ask"); put("askId", d.askId); put("askKind", d.kind.name)
                    put("text", d.text)
                }
                is Delivery.Result -> {
                    put("kind", "result"); put("text", d.text); put("restored", d.restored); put("title", d.title)
                }
                is Delivery.Progress -> { put("kind", "progress"); put("text", d.text) }
                is Delivery.Image -> {
                    put("kind", "image"); put("uri", d.uri); put("name", d.name); put("size", d.size)
                    d.sha256?.let { put("sha256", it) }
                }
                is Delivery.Notice -> { put("kind", "notice"); put("text", d.text) }
            }
        } }).toString().encodeToByteArray()
        check(json.size <= MAX_BYTES) { "delivery ledger full" }
        check(AtomicFiles.write(file, json, durable = true, move = AtomicFiles.Move.Rename)) { "outbox rename failed" }
        this.records.clear()
        this.records.putAll(next)
        writable = true
    }

    private companion object {
        const val MAX_BYTES = 8 * 1024 * 1024
    }
}
