package com.wangzan101.mika.cloud

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Generic multi-subgoal receipt & deduplication ledger (v4.4 C05-2).
 * Works across arbitrary apps/workflows (batch job deliveries, multi-item writes,
 * grouped actions) without hardcoded Chinese phrase parsers or tight count caps.
 */
internal data class SubgoalSpec(
    val id: String,
    val requiredCount: Int = 1,
    val cancelled: Boolean = false,
) {
    init {
        require(id.isNotBlank() && id.length <= 64) { "invalid subgoal id" }
        require(requiredCount >= 1) { "requiredCount must be >= 1" }
    }
}

internal data class SubgoalReceiptV1(
    val subgoalId: String,
    val entityKey: String,
    val status: String,
    val requiredCount: Int,
    val cancelled: Boolean = false,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("subgoal_id", subgoalId)
        put("entity_key", entityKey)
        put("status", status)
        put("required_count", requiredCount)
        if (cancelled) put("cancelled", true)
    }

    companion object {
        const val VERIFIED = "VERIFIED"
        const val DUPLICATE = "DUPLICATE"
        const val FAILED = "FAILED"
    }
}

internal class SubgoalReceiptLedger(initial: List<SubgoalSpec> = emptyList()) {
    private val specs = LinkedHashMap<String, SubgoalSpec>()
    private val verifiedBySubgoal = LinkedHashMap<String, LinkedHashSet<String>>()

    init {
        initial.forEach(::register)
    }

    fun register(spec: SubgoalSpec) {
        specs[spec.id] = spec
        verifiedBySubgoal.getOrPut(spec.id) { LinkedHashSet() }
    }

    fun cancel(subgoalId: String) {
        val current = specs[subgoalId] ?: return
        specs[subgoalId] = current.copy(cancelled = true)
    }

    fun hasVerified(subgoalId: String, entityKey: String): Boolean =
        verifiedBySubgoal[subgoalId]?.contains(entityKey) == true

    fun verifiedCount(subgoalId: String): Int = verifiedBySubgoal[subgoalId]?.size ?: 0

    fun totalVerified(): Int = verifiedBySubgoal.values.sumOf { it.size }

    fun record(subgoalId: String, entityKey: String, verified: Boolean = true, requiredCount: Int = 1): SubgoalReceiptV1 {
        val normalizedId = subgoalId.trim()
        val normalizedKey = entityKey.trim()
        require(normalizedId.isNotEmpty() && normalizedId.length <= 64) { "invalid subgoalId" }
        require(normalizedKey.isNotEmpty() && normalizedKey.length <= 128) { "invalid entityKey" }
        val spec = specs.getOrPut(normalizedId) { SubgoalSpec(normalizedId, requiredCount.coerceAtLeast(1)) }
        val keys = verifiedBySubgoal.getOrPut(normalizedId) { LinkedHashSet() }
        val status = when {
            !verified -> SubgoalReceiptV1.FAILED
            !keys.add(normalizedKey) -> SubgoalReceiptV1.DUPLICATE
            else -> SubgoalReceiptV1.VERIFIED
        }
        return SubgoalReceiptV1(
            subgoalId = spec.id,
            entityKey = normalizedKey,
            status = status,
            requiredCount = spec.requiredCount,
            cancelled = spec.cancelled,
        )
    }

    fun verdict(): String {
        val active = specs.values.filterNot { it.cancelled }
        if (specs.isNotEmpty() && active.isEmpty()) return "CANCELLED"
        if (active.isEmpty()) return "VERIFIED_DONE"
        var verifiedAny = false
        var anyMissing = false
        for (spec in active) {
            val done = verifiedCount(spec.id)
            if (done >= spec.requiredCount) verifiedAny = true else anyMissing = true
        }
        return when {
            !anyMissing -> "VERIFIED_DONE"
            verifiedAny -> "PARTIAL_DONE"
            else -> "FALSE_DONE"
        }
    }
}
