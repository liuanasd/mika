package com.wangzan101.mika.core.cloud

import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Independent decisions, never implied by a rating or result. No public publication option exists. */
enum class KnowledgePurpose(internal val wire: String) {
    DISTILL("distill"), PRIVATE_REUSE("private_reuse"), AUDIT_EXPORT("audit_export")
}

enum class KnowledgeChoice(internal val wire: String) {
    GRANT("grant"), REVOKE("revoke")
}

class KnowledgeReceipt internal constructor(
    val decisionId: String,
    val purpose: KnowledgePurpose,
    val epoch: Long,
    val expiresAt: Long,
)

private const val SETTINGS = "com.android.settings"
private const val TTL_SECONDS = 90L
private const val GRANT_SECONDS = 604_800L
private val DIGEST = Regex("[a-f0-9]{64}")
private val DECISION = Regex("[a-f0-9]{32}")
private val APP_VERSION = Regex("[A-Za-z0-9][A-Za-z0-9._+\\-]{0,79}")
private fun validVersion(version: String) = APP_VERSION.matches(version) && version.any { it in '1'..'9' }

private val TARGET_APP = Regex("""[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+""")
private fun validTarget(pkg: String) = pkg.length in 3..160 && TARGET_APP.matches(pkg) &&
    !pkg.startsWith("com.wangzan101.mika")

/** Binding for one locally initiated task, never a reusable or autonomous grant. */
class KnowledgePlanBinding(
    val appPackage: String,
    val signingDigest: String,
    val goalDigest: String,
    val learningEpoch: Long,
) {
    init {
        require(validTarget(appPackage) && DIGEST.matches(signingDigest) && DIGEST.matches(goalDigest))
        require(signingDigest.any { it != '0' } && goalDigest.any { it != '0' })
        require(learningEpoch in 1L..9_007_199_254_740_991L)
    }
}

private fun JsonObject.text(key: String): String {
    val value = get(key) as? JsonPrimitive
    require(value != null && value.isString)
    return value.content
}

private fun JsonObject.integer(key: String): Long {
    val value = get(key) as? JsonPrimitive
    require(value != null && !value.isString)
    val n = value.content.toLongOrNull()
    require(n != null && n in 0L..9_007_199_254_740_991L && n.toString() == value.content)
    return n
}

private fun identityBinding(token: String, fingerprint: String) =
    MessageDigest.getInstance("SHA-256").digest(
        "mika/knowledge/client/v1\u0000$token\u0000$fingerprint".toByteArray(Charsets.UTF_8)
    )

/**
 * Ephemeral, never serialized or shown in diagnostic strings. Only a real,
 * separately enrolled, per-use user-presence key can authorize these bytes.
 * A challenge alone is not an approval, not even for this device.
 */
class KnowledgeChallenge private constructor(
    val taskId: String,
    val purpose: KnowledgePurpose,
    val choice: KnowledgeChoice,
    val decisionId: String,
    val keyId: String,
    val appVersion: String,
    val appPackage: String,
    val plan: KnowledgePlanBinding?,
    val priorEpoch: Long,
    val expiresAt: Long,
    val challengeExpiresAt: Long,
    private val scopeDigest: String,
    private val nonce: String,
    private val identity: ByteArray,
) {
    val termsVersion: Int get() = 1

    private fun requireFresh() {
        val now = System.currentTimeMillis() / 1_000L
        require(challengeExpiresAt > now && challengeExpiresAt - now <= TTL_SECONDS)
    }

    /** Distinct grant domains. Withdrawal, including a V2 withdrawal, retains the v1 wire. */
    fun signingBytes(): ByteArray {
        requireFresh()
        val domain = if (plan == null) "mika/knowledge/decision/v1" else "mika/knowledge/plan/v2"
        val lines = listOf(
            domain, taskId, decisionId, keyId, purpose.wire, choice.wire,
            termsVersion.toString(), appPackage, appVersion, scopeDigest, priorEpoch.toString(),
            expiresAt.toString(), challengeExpiresAt.toString(), nonce,
        ) + if (plan == null) emptyList() else
            listOf(plan.signingDigest, plan.goalDigest, plan.learningEpoch.toString())
        return lines.joinToString("\n").toByteArray(Charsets.US_ASCII)
    }

    private fun encodedProof(signature: ByteArray, token: String, fingerprint: String): String {
        requireFresh()
        check(MessageDigest.isEqual(identity, identityBinding(token, fingerprint)))
        // AndroidKeyStore P-256 ASN.1 DER. The Relay independently verifies the signature.
        require(signature.size in 8..72 && signature[0].toInt() == 0x30 && signature[1].toInt() == signature.size - 2)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(signature)
    }

    internal fun planHeader(signature: ByteArray, token: String, fingerprint: String): String {
        check(plan != null && choice == KnowledgeChoice.GRANT)
        return "$decisionId.$nonce." + encodedProof(signature, token, fingerprint)
    }

    fun planReceipt(body: JsonObject): KnowledgeReceipt {
        check(plan != null && choice == KnowledgeChoice.GRANT)
        return receipt(body)
    }

    internal fun submission(signature: ByteArray, token: String, fingerprint: String): JsonObject {
        check(plan == null)
        val proof = encodedProof(signature, token, fingerprint)
        return buildJsonObject {
            put("knowledge_decision", buildJsonObject {
                put("op", if (choice == KnowledgeChoice.GRANT) "opt_in" else "withdraw")
                put("task_id", taskId)
                put("purpose", purpose.wire)
                put("decision_id", decisionId)
                put("key_id", keyId)
                put("terms_version", termsVersion)
                put("expected_epoch", priorEpoch)
                put("requested_expiry", expiresAt)
                put("nonce", nonce)
                put("signature", proof)
            })
        }
    }

    internal fun receipt(body: JsonObject): KnowledgeReceipt {
        check(body.size == 5 && body["accepted"] == JsonPrimitive(true))
        check(body.text("decision_id") == decisionId && body.text("purpose") == purpose.wire)
        val epoch = body.integer("epoch")
        check(epoch == priorEpoch + 1 && body.integer("expires_at") == expiresAt)
        return KnowledgeReceipt(decisionId, purpose, epoch, expiresAt)
    }

    internal companion object {
        fun request(
            taskId: String, purpose: KnowledgePurpose, choice: KnowledgeChoice, keyId: String,
            decisionId: String, targetVersion: String?, plan: KnowledgePlanBinding? = null,
        ): JsonObject {
            require(CloudTaskReceipt.ID.matches(taskId) && DIGEST.matches(keyId) && DECISION.matches(decisionId))
            if (choice == KnowledgeChoice.GRANT) require(targetVersion != null && validVersion(targetVersion))
            else require(targetVersion == null)
            if (plan != null) {
                require(choice == KnowledgeChoice.GRANT && purpose != KnowledgePurpose.AUDIT_EXPORT)
                require(targetVersion != null && targetVersion.toLongOrNull()?.let { it > 0 && it.toString() == targetVersion } == true)
            }
            return buildJsonObject {
                put("knowledge_decision", buildJsonObject {
                    put("op", if (plan == null) "challenge" else "plan_challenge")
                    put("task_id", taskId)
                    put("purpose", purpose.wire)
                    put("decision_id", decisionId)
                    put("key_id", keyId)
                    put("choice", choice.wire)
                    put("terms_version", 1)
                    targetVersion?.let { put("target_version", it) }
                    if (plan != null) {
                        put("app_package", plan.appPackage)
                        put("signing_digest", plan.signingDigest)
                        put("goal_digest", plan.goalDigest)
                        put("learning_epoch", plan.learningEpoch)
                    }
                })
            }
        }

        fun receive(
            body: JsonObject, taskId: String, purpose: KnowledgePurpose, choice: KnowledgeChoice,
            keyId: String, decisionId: String, targetVersion: String?, token: String, fingerprint: String,
            plan: KnowledgePlanBinding? = null,
        ): KnowledgeChallenge {
            require(body.size == 12 && body.integer("terms_version") == 1L)
            require(body.text("task_id") == taskId && body.text("decision_id") == decisionId)
            require(body.text("purpose") == purpose.wire && body.text("choice") == choice.wire)
            val version = body.text("app_version")
            val pkg = body.text("app_package")
            require(validTarget(pkg) && validVersion(version))
            val prior = body.integer("prior_epoch")
            val deadline = body.integer("challenge_expires_at")
            val expiry = body.integer("expires_at")
            if (choice == KnowledgeChoice.GRANT) {
                require(pkg == (plan?.appPackage ?: SETTINGS))
                require(targetVersion == version && prior == 0L && expiry == deadline - TTL_SECONDS + GRANT_SECONDS)
            } else {
                require(plan == null && targetVersion == null && prior == 1L && expiry == 0L)
            }
            val scope = body.text("scope_digest")
            val nonce = body.text("nonce")
            require(DIGEST.matches(scope) && DIGEST.matches(nonce))
            return KnowledgeChallenge(
                taskId, purpose, choice, decisionId, keyId, version, pkg, plan, prior, expiry, deadline,
                scope, nonce, identityBinding(token, fingerprint),
            ).also { it.requireFresh() }
        }
    }
}
