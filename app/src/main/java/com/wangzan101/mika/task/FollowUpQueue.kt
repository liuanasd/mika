package com.wangzan101.mika.task

import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.RunProvenance
import com.wangzan101.mika.core.workspace.AtomicFiles
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest

enum class QueuedSource { Explicit, Fallback }

/** Pending user text is process-local. Neither persistence nor an Android Intent grants a fresh submission. */
data class QueuedFollowUp(
    val id: String,
    val conversationId: String,
    val text: String,
    val createdAt: Long = 0L,
    val source: QueuedSource = QueuedSource.Explicit,
    val claimed: Boolean = false,
    val provenance: RunProvenance = RunProvenance(),
    val channelPeer: ChannelPeer? = null,
    val channelMessageId: String? = null,
)

interface FollowUpQueueStore {
    fun load(): List<QueuedFollowUp>
    fun save(items: List<QueuedFollowUp>)
    val needsReview: Boolean get() = false
    fun mayReserve(id: String): Boolean = true
    fun reserveHandoff(id: String, remaining: List<QueuedFollowUp>) = save(remaining)
    fun accepted(id: String) = Unit
}

class MemoryFollowUpQueueStore(initial: List<QueuedFollowUp> = emptyList()) : FollowUpQueueStore {
    private var items = initial.toList()
    @Synchronized override fun load(): List<QueuedFollowUp> = items
    @Synchronized override fun save(items: List<QueuedFollowUp>) { this.items = items.toList() }
}

/**
 * Durable *negative* dedupe only. Save a digest of the opaque message ID and a
 * closed phase; never store the instruction, account, recipient or authority.
 * Any reserve surviving process death is review-only. Legacy non-empty files
 * may contain unsent private text; leave the original untouched for migration
 * and block this queue rather than guessing origin, exposing it or replaying it.
 */
class FileFollowUpQueueStore(private val file: File) : FollowUpQueueStore {
    private enum class Phase { RESERVED, RETIRED, HANDOFF_UNKNOWN, RELAY_ACCEPTED }
    private var seals = linkedMapOf<String, Phase>()
    private var live = emptySet<String>()
    private var readable = false
    private var ready = false

    @Synchronized override fun load(): List<QueuedFollowUp> {
        if (readable) return emptyList()
        readable = true
        try {
            if (file.exists()) {
                check(file.isFile && file.length() in 1L..MAX_BYTES)
                val items = Json.parseToJsonElement(file.readText()).jsonArray
                check(items.size <= MAX_SEALS)
                for (row in items) {
                    val fields = row.jsonObject
                    check(fields.keys == setOf("message_digest_v2", "phase"))
                    val key = fields.getValue("message_digest_v2").jsonPrimitive.content
                    check(DIGEST.matches(key) && !seals.containsKey(key))
                    seals[key] = Phase.valueOf(fields.getValue("phase").jsonPrimitive.content)
                }
            }
            ready = true
        } catch (_: Exception) {
            // A damaged ledger cannot confer permission to hand off again.
            ready = false
        }
        return emptyList()
    }

    override val needsReview: Boolean
        @Synchronized get() = !ready || seals.any { (key, value) ->
            value == Phase.HANDOFF_UNKNOWN || value == Phase.RESERVED && key !in live
        }

    @Synchronized override fun mayReserve(id: String): Boolean =
        ready && seals.size < MAX_SEALS && digest(id) !in seals

    @Synchronized override fun save(items: List<QueuedFollowUp>) = replace(items, null)

    @Synchronized override fun reserveHandoff(id: String, remaining: List<QueuedFollowUp>) =
        replace(remaining, digest(id))

    private fun replace(items: List<QueuedFollowUp>, attempt: String?) {
        check(ready)
        val keep = items.mapTo(linkedSetOf()) { digest(it.id) }
        check(keep.size == items.size)
        if (attempt != null) check(attempt in live && attempt !in keep)
        val next = LinkedHashMap(seals)
        for (key in live - keep) {
            check(next[key] == Phase.RESERVED)
            next[key] = if (attempt == key) Phase.HANDOFF_UNKNOWN else Phase.RETIRED
        }
        for (key in keep - live) {
            check(key !in next) { "follow-up identity retired" }
            next[key] = Phase.RESERVED
        }
        if (live != keep) persist(next)
        live = keep
    }

    @Synchronized override fun accepted(id: String) {
        val key = digest(id)
        check(ready && seals[key] == Phase.HANDOFF_UNKNOWN)
        persist(LinkedHashMap(seals).apply { put(key, Phase.RELAY_ACCEPTED) })
    }

    private fun persist(next: LinkedHashMap<String, Phase>) {
        ready = false
        check(next.size <= MAX_SEALS)
        val json = JsonArray(next.map { (id, phase) ->
            buildJsonObject {
                put("message_digest_v2", id)
                put("phase", phase.name)
            }
        }).toString().encodeToByteArray()
        check(json.size <= MAX_BYTES)
        file.parentFile?.mkdirs()
        check(AtomicFiles.write(file, json, durable = true, move = AtomicFiles.Move.Rename))
        seals = next
        ready = true
    }

    private fun digest(id: String): String {
        require(id.isNotBlank() && id.length <= 512)
        val bytes = MessageDigest.getInstance("SHA-256").digest(("mika.followup.v2:" + id).encodeToByteArray())
        val alphabet = "0123456789abcdef"
        return buildString(64) {
            for (b in bytes) {
                append(alphabet[(b.toInt() ushr 4) and 15])
                append(alphabet[b.toInt() and 15])
            }
        }
    }

    private companion object {
        const val MAX_SEALS = 16_384
        const val MAX_BYTES = 2L * 1024 * 1024
        val DIGEST = Regex("[0-9a-f]{64}")
    }
}

/**
 * The identity callback supplies an opaque live object. Never serialize it.
 * A service stop, credential change or loss of the writer makes the old item
 * ineligible, including when an earlier ACTION_ENQUEUE Intent arrives late.
 */
class FollowUpQueue(
    private val store: FollowUpQueueStore = MemoryFollowUpQueueStore(),
    private val identity: () -> Any? = { null },
) {
    private val _changes = MutableStateFlow<List<QueuedFollowUp>>(emptyList())
    val changes: StateFlow<List<QueuedFollowUp>> = _changes.asStateFlow()
    private val owners = mutableMapOf<String, Any>()
    private var blocked = false
    private var review = false

    init {
        // No session or STOP proof survives a restart, including old in-memory adapters.
        try {
            review = store.load().isNotEmpty()
        } catch (_: Exception) { blocked = true }
    }

    @Synchronized fun needsReview(): Boolean = blocked || review || store.needsReview
    @Synchronized fun requireReview() { review = true }

    private fun QueuedFollowUp.matches(other: QueuedFollowUp): Boolean =
        copy(createdAt = 0, claimed = false) == other.copy(createdAt = 0, claimed = false)

    @Synchronized
    fun add(item: QueuedFollowUp): Boolean {
        if (blocked || item.id.isBlank() || item.id.length > 512 || item.conversationId.isBlank() ||
            item.conversationId.length > 512 || item.text.isBlank() || item.text.length > 4096) return false
        val owner = identity() ?: return false
        val current = _changes.value
        val prior = current.firstOrNull { it.id == item.id }
        if (prior != null) return owners[item.id] === owner && prior.matches(item)
        if (current.size >= 32 || !store.mayReserve(item.id) || !publish(current + item.copy(claimed = false))) return false
        owners[item.id] = owner
        return true
    }

    /** A delayed enqueue Intent may claim an existing item, never recreate one. */
    @Synchronized
    fun matchesCurrent(item: QueuedFollowUp): Boolean {
        val owner = owners[item.id] ?: return false
        return !blocked && owner === identity() && _changes.value.any { it.matches(item) }
    }

    /** Only the first successful durable reservation permits the submitting coroutine to proceed. */
    @Synchronized
    fun beginHandoff(item: QueuedFollowUp): Any? {
        if (!matchesCurrent(item)) return null
        val next = _changes.value.filterNot { it.id == item.id }
        try {
            store.reserveHandoff(item.id, next)
        } catch (_: Exception) {
            blocked = true
            return null
        }
        val owner = owners.remove(item.id)
        _changes.value = next
        return owner
    }

    @Synchronized fun relayAccepted(id: String) {
        try { store.accepted(id) } catch (_: Exception) { blocked = true }
    }

    @Synchronized fun cancel(id: String): QueuedFollowUp? {
        val item = _changes.value.firstOrNull { it.id == id && !it.claimed } ?: return null
        return if (remove(id)) item else null
    }

    @Synchronized
    fun claimNext(isFree: (String) -> Boolean, onlyConversation: String? = null,
        alreadyStarted: (QueuedFollowUp) -> Boolean = { false }): List<QueuedFollowUp> {
        if (blocked) return emptyList()
        val owner = identity() ?: return emptyList()
        val item = _changes.value.firstOrNull {
            !it.claimed && owners[it.id] === owner && !alreadyStarted(it) &&
                (onlyConversation == null || it.conversationId == onlyConversation) && isFree(it.conversationId)
        } ?: return emptyList()
        _changes.value = _changes.value.map { if (it.id == item.id) it.copy(claimed = true) else it }
        return listOf(item)
    }

    @Synchronized fun remove(id: String): Boolean {
        val current = _changes.value
        if (current.none { it.id == id }) return false
        return publish(current.filterNot { it.id == id })
    }

    @Synchronized fun clear(): List<QueuedFollowUp> {
        val current = _changes.value
        if (current.isEmpty() || !publish(emptyList())) return emptyList()
        return current
    }

    @Synchronized fun dropConversation(conversationId: String) {
        val current = _changes.value
        if (current.none { it.conversationId == conversationId }) return
        publish(current.filterNot { it.conversationId == conversationId })
    }

    /** A stopped owner or ambiguous result cannot release its queued successors. */
    @Synchronized fun interrupt(conversationId: String? = null): Boolean {
        val previous = _changes.value
        val keep = previous.filter { conversationId != null && it.conversationId != conversationId }
        if (previous.size == keep.size) return false
        review = true
        publish(keep)
        return true
    }

    @Synchronized fun pendingFor(conversationId: String): List<QueuedFollowUp> =
        _changes.value.filter { it.conversationId == conversationId && !it.claimed }

    @Synchronized fun containsId(id: String): Boolean = _changes.value.any { it.id == id }

    @Synchronized fun contains(conversationId: String): Boolean =
        _changes.value.any { it.conversationId == conversationId && !it.claimed }

    private fun publish(items: List<QueuedFollowUp>): Boolean {
        val next = items.toList()
        return try {
            store.save(next)
            owners.keys.retainAll(next.map { it.id }.toSet())
            _changes.value = next
            true
        } catch (_: Exception) {
            // A stale ID or storage failure cannot be treated as authorisation.
            blocked = true
            false
        }
    }
}
