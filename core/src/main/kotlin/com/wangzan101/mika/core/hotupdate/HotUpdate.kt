package com.wangzan101.mika.core.hotupdate

import com.wangzan101.mika.core.workspace.AtomicFiles
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
)

class HotUpdateRejected(val code: String, message: String) : Exception("$code: $message")

/**
 * Layer-A A/B dual-slot hot update manager for skills, plugins, and runtime configuration.
 *
 * Security & Reliability guarantees:
 * 1. Manifest Ed25519 signature must verify against the APK-pinned [pinnedPublicKey].
 * 2. Every item's SHA-256 must match its payload, and paths cannot escape the slot directory or contain `.dex`/`.so`/`.apk`.
 * 3. Staged updates enter [SlotPhase.PENDING_CONFIRM] in the inactive slot (never overwriting active stable slot).
 * 4. Activated updates run in [SlotPhase.TRIAL]; crash/unclean restart within 60s OR 2 consecutive core task
 *    init failures automatically rolls back to [previousSlot], disables the faulty release, archives it, and reports.
 */
class HotUpdateSlotManager(
    private val rootDir: File,
    private val pinnedPublicKey: ByteArray,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onRollback: (releaseId: String, reason: String) -> Unit = { _, _ -> },
) {
    private val stateFile = File(rootDir, "state.json")
    private val archiveDir = File(rootDir, "archive")
    private val lock = Any()

    fun state(): HotUpdateState = synchronized(lock) { loadState() }

    fun slotDir(slot: Slot): File = File(rootDir, if (slot == Slot.A) "slot_a" else "slot_b")

    fun activeDir(): File = slotDir(state().activeSlot)

    /**
     * Verifies Ed25519 signature + item SHA-256 digests and stages payloads into the inactive slot.
     * Moves state to [SlotPhase.PENDING_CONFIRM] awaiting confirmation before activation.
     */
    fun stage(manifestJson: String, payloads: Map<String, ByteArray>): HotUpdateState = synchronized(lock) {
        val manifest = runCatching { JSON.decodeFromString<HotUpdateManifest>(manifestJson) }
            .getOrElse { throw HotUpdateRejected("invalid_manifest", "Malformed index.json") }
        if (manifest.version != 1 || manifest.releaseId.isBlank() || !SAFE_ID.matches(manifest.releaseId)) {
            throw HotUpdateRejected("invalid_manifest", "Unsupported version or releaseId")
        }
        val cur = loadState()
        if (manifest.releaseId in cur.disabledReleases) {
            throw HotUpdateRejected("release_disabled", "Release ${manifest.releaseId} was previously disabled after failure")
        }
        if (!Ed25519Verifier.verify(manifest.canonicalPayload(), manifest.signature, pinnedPublicKey)) {
            throw HotUpdateRejected("bad_signature", "Ed25519 signature verification failed")
        }
        if (manifest.items.isEmpty() || manifest.items.size > MAX_ITEMS) {
            throw HotUpdateRejected("invalid_items", "Item count out of bounds")
        }

        val targetSlot = cur.activeSlot.other()
        val targetDir = slotDir(targetSlot)
        if (targetDir.exists()) targetDir.deleteRecursively()
        targetDir.mkdirs()

        for (item in manifest.items) {
            if (item.kind !in ALLOWED_KINDS) {
                throw HotUpdateRejected("disallowed_kind", "Kind ${item.kind} not allowed in Layer A")
            }
            if (!isSafeRelativePath(item.path)) {
                throw HotUpdateRejected("unsafe_path", "Unsafe or executable path: ${item.path}")
            }
            if (!SHA256_RE.matches(item.sha256)) {
                throw HotUpdateRejected("invalid_sha256", "Malformed sha256 for ${item.name}")
            }
            val bytes = payloads[item.path]
                ?: throw HotUpdateRejected("missing_payload", "Missing payload for ${item.path}")
            val actualHash = Ed25519Verifier.sha256Hex(bytes)
            if (!actualHash.equals(item.sha256, ignoreCase = true)) {
                targetDir.deleteRecursively()
                throw HotUpdateRejected("sha256_mismatch", "SHA-256 mismatch for ${item.name}")
            }
            val out = File(targetDir, item.path)
            out.parentFile?.mkdirs()
            out.writeBytes(bytes)
        }
        AtomicFiles.write(File(targetDir, "index.json"), manifestJson, durable = false)

        val next = cur.copy(
            pendingReleaseId = manifest.releaseId,
            phase = SlotPhase.PENDING_CONFIRM,
        )
        saveState(next)
        next
    }

    /**
     * Activates the staged inactive slot in [SlotPhase.TRIAL].
     * Optionally runs [validateLoadedSlot] right away; if validation throws/returns false, rolls back immediately.
     */
    fun confirmAndActivate(validateLoadedSlot: (File) -> Boolean = { true }): HotUpdateState = synchronized(lock) {
        val cur = loadState()
        val pending = cur.pendingReleaseId
            ?: throw HotUpdateRejected("no_pending_update", "No staged update awaiting confirmation")
        val nextSlot = cur.activeSlot.other()
        val trialState = cur.copy(
            activeSlot = nextSlot,
            previousSlot = cur.activeSlot,
            activeReleaseId = pending,
            previousReleaseId = cur.activeReleaseId,
            pendingReleaseId = null,
            phase = SlotPhase.TRIAL,
            activatedAtMs = clock(),
            consecutiveInitFailures = 0,
        )
        saveState(trialState)
        val valid = runCatching { validateLoadedSlot(slotDir(nextSlot)) }.getOrDefault(false)
        if (!valid) {
            return@synchronized rollbackLocked(trialState, "invalid_config")
        }
        trialState
    }

    /**
     * Called on app startup: if the app restarted while in [SlotPhase.TRIAL] within 60 seconds
     * of activation, treats it as a crash induced by the hot update and automatically rolls back.
     */
    fun checkStartupHealth(): HotUpdateState = synchronized(lock) {
        val cur = loadState()
        if (cur.phase == SlotPhase.TRIAL && cur.previousSlot != null) {
            val elapsed = clock() - cur.activatedAtMs
            if (elapsed in 0..TRIAL_CRASH_WINDOW_MS) {
                return@synchronized rollbackLocked(cur, "crash_within_60s")
            }
        }
        cur
    }

    /**
     * Called after each core task initialization attempt.
     * - 2 consecutive failures in [SlotPhase.TRIAL] -> automatic rollback + disable + report.
     * - Success after >= 60s trial window -> promotes active slot to [SlotPhase.STABLE].
     */
    fun recordTaskInitOutcome(success: Boolean): HotUpdateState = synchronized(lock) {
        val cur = loadState()
        if (cur.phase != SlotPhase.TRIAL) return@synchronized cur
        if (!success) {
            val failures = cur.consecutiveInitFailures + 1
            val updated = cur.copy(consecutiveInitFailures = failures)
            if (failures >= MAX_CONSECUTIVE_INIT_FAILURES && cur.previousSlot != null) {
                return@synchronized rollbackLocked(updated, "consecutive_init_failures")
            }
            saveState(updated)
            return@synchronized updated
        }
        val elapsed = clock() - cur.activatedAtMs
        val next = if (elapsed >= TRIAL_CRASH_WINDOW_MS) {
            cur.copy(phase = SlotPhase.STABLE, consecutiveInitFailures = 0)
        } else {
            cur.copy(consecutiveInitFailures = 0)
        }
        saveState(next)
        next
    }

    fun manualRollback(reason: String = "manual_rollback"): HotUpdateState = synchronized(lock) {
        val cur = loadState()
        if (cur.previousSlot == null) return@synchronized cur
        rollbackLocked(cur, reason)
    }

    private fun rollbackLocked(cur: HotUpdateState, reason: String): HotUpdateState {
        val prevSlot = cur.previousSlot ?: return cur
        val badRelease = cur.activeReleaseId
        val badDir = slotDir(cur.activeSlot)
        if (badDir.isDirectory) {
            val dest = File(archiveDir, "${badRelease}_${clock()}")
            dest.parentFile?.mkdirs()
            runCatching { badDir.copyRecursively(dest, overwrite = true) }
        }
        val rolled = cur.copy(
            activeSlot = prevSlot,
            previousSlot = null,
            activeReleaseId = cur.previousReleaseId ?: "builtin",
            previousReleaseId = null,
            pendingReleaseId = null,
            phase = SlotPhase.STABLE,
            activatedAtMs = 0L,
            consecutiveInitFailures = 0,
            disabledReleases = cur.disabledReleases + badRelease,
        )
        saveState(rolled)
        runCatching { onRollback(badRelease, reason) }
        return rolled
    }

    private fun isSafeRelativePath(path: String): Boolean {
        if (path.isBlank() || path.startsWith("/") || path.startsWith("\\") || ".." in path || ":" in path) return false
        val lower = path.lowercase()
        // Never permit dynamic executable code (dex/so/apk/jar) in Layer-A hot updates.
        if (FORBIDDEN_EXTENSIONS.any { lower.endsWith(it) }) return false
        return SAFE_PATH.matches(path)
    }

    private fun loadState(): HotUpdateState {
        if (!stateFile.isFile) return HotUpdateState()
        return runCatching { JSON.decodeFromString<HotUpdateState>(stateFile.readText()) }
            .getOrDefault(HotUpdateState())
    }

    private fun saveState(s: HotUpdateState) {
        rootDir.mkdirs()
        AtomicFiles.write(stateFile, JSON.encodeToString(s), durable = false)
    }

    companion object {
        const val TRIAL_CRASH_WINDOW_MS = 60_000L
        const val MAX_CONSECUTIVE_INIT_FAILURES = 2
        private const val MAX_ITEMS = 100
        private val ALLOWED_KINDS = setOf("skill", "plugin", "config")
        private val FORBIDDEN_EXTENSIONS = listOf(".dex", ".odex", ".vdex", ".so", ".apk", ".jar", ".class")
        private val SHA256_RE = Regex("^[0-9a-fA-F]{64}$")
        private val SAFE_ID = Regex("^[A-Za-z0-9._-]{1,64}$")
        private val SAFE_PATH = Regex("^[A-Za-z0-9._/-]{1,180}$")
        private val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}
