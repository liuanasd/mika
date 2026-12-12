package com.wangzan101.mika.core.cloud

import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val INCARNATION = Regex("[a-f0-9]{32}")
private val DIGEST = Regex("[a-f0-9]{64}")

/**
 * Scoped v1 extension for the admission deny ledger ONLY. Neither a v2
 * execution lease nor an attestation that the phone or a side effect stopped.
 */
class CloudFenceSession(val bootId: String, val sessionId: String, val keyId: String) {
    init {
        require(INCARNATION.matches(bootId) && INCARNATION.matches(sessionId) && DIGEST.matches(keyId))
        require(bootId != sessionId && bootId.any { it != '0' } && sessionId.any { it != '0' } && keyId.any { it != '0' })
    }

    /** The persistent ledger never needs raw device IDs, session handles or a key. */
    fun localBinding(taskId: String, ownerScope: String): String {
        require(CloudTaskReceipt.ID.matches(taskId) && DIGEST.matches(ownerScope))
        return digest("mika/stop/local/v1\n$ownerScope\n$taskId\n$bootId\n$sessionId\n$keyId")
    }
}

class CloudStatusRead internal constructor(
    val task: CloudTaskReceipt,
    val relayCancellation: Boolean,
    internal val pauseAck: JsonObject? = null,
    val controlOnly: Boolean = false,
    val observation: Observation? = null,
) {
    // Non-authoritative metadata; never substituted for the task status.
    enum class Observation { ACTIVE, WAITING }
}

class CloudFenceReceipt internal constructor(
    val taskId: String, val leaseEpoch: Long, val stopEpoch: Long, val digest: String,
)

private fun digest(text: String) = MessageDigest.getInstance("SHA-256")
    .digest(text.toByteArray(Charsets.US_ASCII)).joinToString("") { "%02x".format(it.toInt() and 255) }

private fun JsonObject.string(key: String): String {
    val value = get(key) as? JsonPrimitive
    require(value != null && value.isString)
    return value.content
}

private fun JsonObject.epoch(key: String): Long {
    val value = get(key) as? JsonPrimitive
    require(value != null && !value.isString)
    val number = value.content.toLongOrNull()
    require(number != null && number > 0 && number.toString() == value.content)
    return number
}

/** Go Encoder's compact ASCII envelope + trailing newline. A repeated key must not
 * be silently collapsed by the JSON parser. No arbitrary server text is persisted.
 */
private fun flatObject(raw: String): JsonObject {
    val text = raw.trimEnd('\r', '\n')
    require(raw.length in 2..2048 && text.all { it.code in 32..126 && it != '\\' })
    val body = Json.parseToJsonElement(text) as JsonObject
    require(body.toString() == text && body.values.all { it is JsonPrimitive })
    return body
}

internal fun relayCancellation(raw: String, taskId: String): Boolean = runCatching {
    val text = raw.trimEnd('\r', '\n')
    val root = Json.parseToJsonElement(text) as JsonObject
    root.toString() == text && root.string("task_id") == taskId &&
        root.string("status") == "CANCELLED" && root["stop_receipt"] == buildJsonObject {
            put("scope", "RELAY_TASK_ONLY")
            put("device_fence", "UNVERIFIED")
            put("in_flight_outcome", "UNKNOWN")
        }
}.getOrDefault(false)

/** Not serializable. One challenge, the authenticated claim session and no other role. */
class CloudFenceChallenge private constructor(
    val taskId: String, val session: CloudFenceSession,
    private val scope: String, private val service: String,
    private val lease: Long, private val stop: Long, private val nonce: String,
    private val expiresAt: Long, private val credentialBinding: ByteArray,
) {
    fun fresh(): Boolean {
        val now = System.currentTimeMillis() / 1000
        return expiresAt > now && expiresAt - now <= 30
    }

    /** The final two fields are constants. No API here can sign "all work has stopped". */
    fun signingBytes(): ByteArray {
        require(fresh())
        return listOf(
            "mika/stop/fence/v1", taskId, session.bootId, session.sessionId, session.keyId,
            scope, service, lease.toString(), stop.toString(), nonce, expiresAt.toString(),
            "NO_NEW_ADMISSION", "UNKNOWN",
        ).joinToString("\n").toByteArray(Charsets.US_ASCII)
    }

    internal fun request(signature: ByteArray, token: String, fingerprint: String): JsonObject {
        require(fresh() && MessageDigest.isEqual(credentialBinding, bind(token, fingerprint)))
        require(signature.size in 8..72 && signature[0].toInt() == 0x30 &&
            signature[1].toInt() == signature.size - 2)
        return buildJsonObject {
            put("task_id", taskId)
            put("op", "stop_fence")
            put("nonce", nonce)
            put("signature", Base64.getUrlEncoder().withoutPadding().encodeToString(signature))
        }
    }

    internal fun receipt(raw: String): CloudFenceReceipt {
        val body = flatObject(raw)
        check(body.size == 8 && body.string("task_id") == taskId && body.string("status") == "CANCELLED")
        check(body.string("scope") == "DEVICE_ADMISSION_ONLY" && body.string("device_fence") == "NO_NEW_ADMISSION" &&
            body.string("in_flight_outcome") == "UNKNOWN")
        check(body.epoch("lease_epoch") == lease && body.epoch("stop_epoch") == stop && body.string("scope_digest") == scope)
        return CloudFenceReceipt(taskId, lease, stop, digest(body.toString()))
    }

    internal companion object {
        private fun bind(token: String, fingerprint: String) = MessageDigest.getInstance("SHA-256")
            .digest("mika/stop/session/v1\u0000$token\u0000$fingerprint".toByteArray(Charsets.UTF_8))

        fun receive(
            raw: String, taskId: String, session: CloudFenceSession, token: String, fingerprint: String,
        ): CloudFenceChallenge {
            val body = flatObject(raw)
            require(body.size == 10 && body.string("task_id") == taskId)
            require(body.string("boot_id") == session.bootId && body.string("session_id") == session.sessionId &&
                body.string("key_id") == session.keyId)
            val service = body.string("service_id")
            val scope = body.string("scope_digest")
            val nonce = body.string("nonce")
            require(INCARNATION.matches(service) && DIGEST.matches(scope) && DIGEST.matches(nonce))
            require(service.any { it != '0' } && scope.any { it != '0' } && nonce.any { it != '0' })
            return CloudFenceChallenge(taskId, session, scope, service, body.epoch("lease_epoch"),
                body.epoch("stop_epoch"), nonce, body.epoch("expires_at"), bind(token, fingerprint))
                .also { require(it.fresh()) }
        }
    }
}
