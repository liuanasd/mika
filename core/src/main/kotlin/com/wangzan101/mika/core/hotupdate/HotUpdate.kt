package com.wangzan101.mika.core.hotupdate

import com.wangzan101.mika.core.workspace.AtomicFiles
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.io.File
import java.security.MessageDigest
import java.util.Base64

@Serializable
data class HotUpdateItem(
    val name: String,
    val kind: String, // "skill" | "plugin" | "config"
    val path: String,
    val sha256: String,
    val version: String = "1",
)

@Serializable
data class HotUpdateManifest(
    val version: Int = 1,
    val releaseId: String,
    val publishedAtMs: Long,
    val items: List<HotUpdateItem>,
    val signature: String,
) {
    /** Canonical byte payload covered by the Ed25519 signature (excludes [signature] itself). */
    fun canonicalPayload(): ByteArray {
        val sb = StringBuilder()
        sb.append("v=").append(version)
            .append("\nreleaseId=").append(releaseId)
            .append("\npublishedAtMs=").append(publishedAtMs)
            .append("\nitems=")
        for (item in items.sortedBy { "${it.kind}:${it.name}" }) {
            sb.append('\n')
                .append(item.kind).append('|')
                .append(item.name).append('|')
                .append(item.path).append('|')
                .append(item.version).append('|')
                .append(item.sha256.lowercase())
        }
        return sb.toString().toByteArray(Charsets.UTF_8)
    }
}

/**
 * Ed25519 signature & SHA-256 verifier for Layer-A hot-update manifests.
 * Backed by pure-Kotlin RFC 8032 [Ed25519Pure] so it runs identically on JDK 17 and Android API 29-36.
 */
object Ed25519Verifier {
    fun generateKeyPair(): Ed25519Pure.KeyPairBytes = Ed25519Pure.generateKeyPair()

    fun sign(payload: ByteArray, seed: ByteArray): String =
        Base64.getEncoder().encodeToString(Ed25519Pure.sign(payload, seed))

    fun publicKeyFromBase64(b64: String): ByteArray = Ed25519Pure.decodeRawPublicKey(b64)

    fun verify(payload: ByteArray, signatureBase64: String, publicKey: ByteArray): Boolean = runCatching {
        val sigBytes = Base64.getDecoder().decode(signatureBase64.trim())
        Ed25519Pure.verify(payload, sigBytes, publicKey)
    }.getOrDefault(false)

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

enum class Slot { A, B; fun other(): Slot = if (this == A) B else A }

enum class SlotPhase { STABLE, PENDING_CONFIRM, TRIAL }

@Serializable
data class HotUpdateState(
    val activeSlot: Slot = Slot.A,
    val previousSlot: Slot? = null,
    val activeReleaseId: String = "builtin",
    val previousReleaseId: String? = null,
    val pendingReleaseId: String? = null,
    val phase: SlotPhase = SlotPhase.STABLE,
    val activatedAtMs: Long = 0L,
    val consecutiveInitFailures: Int = 0,
    val disabledReleases: Set<String> = emptySet(),
    // Null identifies a pre-migration slot or the APK-bundled fallback.
    val activeGeneration: String? = null,
    val previousGeneration: String? = null,
    val pendingGeneration: String? = null,
)

class HotUpdateRejected(val code: String, message: String) : Exception("$code: $message")

/** Layer A: only signed declarative assets. No APKs, executable plugins, or scripts. */
class HotUpdateSlotManager(
    rootDir: File,
    pinnedPublicKey: ByteArray,
    clock: () -> Long = System::currentTimeMillis,
    onRollback: (releaseId: String, reason: String) -> Unit = { _, _ -> },
) {
    private val slots = FileSlotStore(rootDir, clock, onRollback, archiveRejectedResources = true)
    private val key = pinnedPublicKey.copyOf()

    fun state() = slots.state()

    /** Only journaled, verified resources may override the assets bundled in the APK. */
    fun activeDir(): File = slots.locked { s ->
        // A missing journal or a rollback to builtin can leave pre-migration
        // files in slot_a. Preserve them, but never expose them as APK assets.
        if (s.activeReleaseId == "builtin") {
            throw HotUpdateRejected("no_active_resources", "Use APK-bundled resources")
        }
        val dir = slots.active(s)
        if (!verifyDisk(dir, s.activeReleaseId)) {
            throw HotUpdateRejected("invalid_active", "Refusing to serve an unverified slot")
        }
        dir
    }

    fun stage(manifestJson: String, payloads: Map<String, ByteArray>): HotUpdateState {
        val manifest = verifiedManifest(manifestJson)
        return slots.stage(manifest.releaseId) { tmp ->
            var total = 0L
            for (item in manifest.items) {
                val bytes = payloads[item.path] ?: throw HotUpdateRejected("missing_payload", "Missing item")
                total += bytes.size
                if (total > MAX_BYTES) throw HotUpdateRejected("oversize", "Resource budget exceeded")
                val out = File(tmp, item.path)
                out.parentFile?.mkdirs()
                check(AtomicFiles.write(out, bytes, durable = true))
                if (!Ed25519Verifier.sha256Hex(out.readBytes()).equals(item.sha256, ignoreCase = true)) {
                    throw HotUpdateRejected("sha256_mismatch", "Resource digest mismatch")
                }
            }
            check(AtomicFiles.write(File(tmp, INDEX), manifestJson, durable = true))
        }
    }

    private fun verifiedManifest(source: String): HotUpdateManifest {
        if (source.length > MAX_INDEX) throw HotUpdateRejected("invalid_manifest", "Oversize manifest")
        val m = runCatching { Json.decodeFromString<HotUpdateManifest>(source) }
            .getOrElse { throw HotUpdateRejected("invalid_manifest", "Malformed index.json") }
        if (m.version != 1 || !SAFE_ID.matches(m.releaseId) || m.releaseId == "builtin") {
            throw HotUpdateRejected("invalid_manifest", "Unsupported version or releaseId")
        }
        if (m.items.size !in 1..MAX_ITEMS || m.items.distinctBy { it.path }.size != m.items.size ||
            m.items.distinctBy { it.kind to it.name }.size != m.items.size
        ) throw HotUpdateRejected("invalid_items", "Invalid or duplicate resources")
        for (item in m.items) {
            if (!SAFE_ID.matches(item.name) || !SAFE_ID.matches(item.version) ||
                !SAFE_PATH.matches(item.path) || item.path.split('/').any { it in setOf("", ".", "..") } ||
                !allowed(item)
            ) throw HotUpdateRejected("unsafe_path", "Invalid or executable resource")
            if (!SHA256_RE.matches(item.sha256)) throw HotUpdateRejected("invalid_sha256", "Malformed digest")
        }
        if (!Ed25519Verifier.verify(m.canonicalPayload(), m.signature, key)) {
            throw HotUpdateRejected("bad_signature", "Ed25519 signature verification failed")
        }
        return m
    }

    private fun allowed(item: HotUpdateItem) = when (item.kind) {
        "skill" -> item.path.startsWith("skills/") && item.path.endsWith(".md")
        "plugin" -> item.path.startsWith("plugins/") && item.path.endsWith(".json")
        "config" -> item.path.startsWith("config/") && item.path.endsWith(".json")
        else -> false
    }

    /** Re-open the journaled generation; neither an old verification result nor a callback can waive this. */
    private fun verifyDisk(dir: File, releaseId: String): Boolean {
        val index = File(dir, INDEX)
        if (!index.isFile || index.length() > MAX_INDEX || Files.isSymbolicLink(index.toPath())) return false
        val manifest = verifiedManifest(index.readText())
        if (manifest.releaseId != releaseId) return false
        val allowed = manifest.items.mapTo(mutableSetOf(INDEX)) { it.path }
        if (dir.walkTopDown().any { Files.isSymbolicLink(it.toPath()) ||
                (!it.isDirectory && it.relativeTo(dir).invariantSeparatorsPath !in allowed) }) return false
        var total = 0L
        for (item in manifest.items) {
            val file = File(dir, item.path)
            total += file.length()
            if (!file.isFile || total > MAX_BYTES) return false
            val data = file.readBytes()
            if (!Ed25519Verifier.sha256Hex(data).equals(item.sha256, ignoreCase = true)) return false
            if (item.path.endsWith(".json") && Json.parseToJsonElement(data.decodeToString(throwOnInvalidSequence = true)) !is JsonObject) return false
        }
        return true
    }

    fun confirmAndActivate(validateLoadedSlot: (File) -> Boolean = ::readableSlot): HotUpdateState =
        slots.activate { dir, id -> verifyDisk(dir, id) && validateLoadedSlot(dir) }

    fun checkStartupHealth() = slots.startup(::verifyDisk)

    fun finishStartup() = slots.outcome(true, ::verifyDisk)

    fun recordTaskInitOutcome(success: Boolean) = slots.outcome(success, ::verifyDisk)

    fun manualRollback(reason: String = "manual_rollback") = slots.rollback(reason)

    companion object {
        const val TRIAL_CRASH_WINDOW_MS = 60_000L
        const val MAX_CONSECUTIVE_INIT_FAILURES = 2
        private const val MAX_ITEMS = 100
        private const val MAX_BYTES = 16L * 1024 * 1024
        private const val MAX_INDEX = 128 * 1024
        private const val INDEX = "index.json"
        private val SHA256_RE = Regex("^[0-9a-fA-F]{64}$")
        private val SAFE_ID = Regex("^[A-Za-z0-9._-]{1,64}$")
        private val SAFE_PATH = Regex("^[A-Za-z0-9._/-]{1,180}$")

        private fun readableSlot(dir: File) = dir.isDirectory && dir.canRead()
    }
}
