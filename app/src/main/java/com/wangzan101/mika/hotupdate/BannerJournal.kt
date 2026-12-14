package com.wangzan101.mika.hotupdate

import com.wangzan101.mika.core.workspace.AtomicFiles
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** Single-process About-page resource store. Never share roots with APK or Layer-A v1.
 * All disk access belongs on IO. One atomic pointer binds the candidate and replay floor.
 * The page can only obtain text, never a path, unverified payload, URL or executable object.
 */
internal class BannerJournal(
    private val root: File,
    private val verifier: StatusBannerV2,
    private val elapsedMs: () -> Long,
) {
    @Serializable private enum class Phase { PENDING_UNTRIED, TRIAL_STARTED, SETTLED }
    @Serializable private data class Ref(val slot: String, val hash: String, val sequence: Long, val id: String) {
        fun file(root: File): File {
            require(slot == "a" || slot == "b")
            require(HASH.matches(hash) && sequence in 1..StatusBannerV2.MAX_SEQUENCE)
            return File(root, "$slot-$hash.json")
        }
    }
    @Serializable private data class State(
        val high: Ref,
        val phase: Phase,
        val stable: Ref?,
        val previous: Ref?,
    )

    class Display internal constructor(val banner: VerifiedBanner, val trial: Boolean)
    private val pointer = File(root, "state.json")
    private var live: Display? = null
    private var renderedAt: Long? = null

    private fun read(file: File, limit: Int): ByteArray {
        require(!Files.isSymbolicLink(root.toPath()) && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS))
        val size = file.length()
        require(size in 1..limit.toLong())
        return DataInputStream(Files.newInputStream(file.toPath(), NOFOLLOW_LINKS)).use {
            ByteArray(size.toInt()).also { bytes -> it.readFully(bytes); require(it.read() == -1) }
        }
    }

    private fun write(file: File, data: ByteArray) {
        require(!Files.isSymbolicLink(root.toPath()) && (root.isDirectory || root.mkdirs()))
        require(!Files.isSymbolicLink(AtomicFiles.tempFor(file).toPath()))
        check(AtomicFiles.write(file, data, durable = true))
    }

    private fun load(): State? {
        require(!Files.isSymbolicLink(root.toPath()))
        if (Files.notExists(pointer.toPath(), NOFOLLOW_LINKS)) {
            // Never reset the high water mark if a journal disappeared but generations survive.
            require(!root.exists() || root.listFiles()?.none { FILE.matches(it.name) } == true)
            return null
        }
        val raw = read(pointer, 4096).decodeToString(throwOnInvalidSequence = true)
        val s = Json.decodeFromString<State>(raw)
        require(Json.encodeToString(s) == raw)
        listOfNotNull(s.high, s.stable, s.previous).forEach { it.file(root) }
        require(s.stable == null || s.stable.sequence < s.high.sequence ||
            (s.phase == Phase.SETTLED && s.stable == s.high))
        require(s.previous == null || (s.stable != null && s.previous.sequence < s.stable.sequence))
        return s
    }

    private fun save(s: State) {
        write(pointer, Json.encodeToString(s).toByteArray())
        val keep = listOfNotNull(s.stable, s.previous, s.high.takeIf { s.phase != Phase.SETTLED })
            .map { it.file(root) }
        root.listFiles()?.filter { FILE.matches(it.name) && it !in keep }?.forEach {
            if (Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS)) it.delete()
        }
    }

    private fun checked(ref: Ref, confirmed: Boolean = false): VerifiedBanner {
        val raw = read(ref.file(root), StatusBannerV2.MAX_ENVELOPE)
        val banner = if (confirmed) verifier.verifyConfirmed(raw) else verifier.verify(raw)
        require(banner.manifestHash == ref.hash && banner.sequence == ref.sequence && banner.releaseId == ref.id)
        return banner
    }

    private fun recover(): State? {
        val s = load() ?: return null
        if (s.phase != Phase.TRIAL_STARTED || live != null) return s
        // A different process cannot inherit render proof, irrespective of how long it was off.
        return s.copy(phase = Phase.SETTLED).also(::save)
    }

    @Synchronized fun stage(data: ByteArray): Boolean {
        require(data.size in 1..StatusBannerV2.MAX_ENVELOPE)
        val snapshot = data.copyOf()
        val b = verifier.verify(snapshot)
        val s = recover()
        if (s != null) {
            if (b.sequence == s.high.sequence) {
                require(b.manifestHash == s.high.hash)
                return false // idempotent delivery, including a failed or interrupted trial
            }
            require(b.sequence > s.high.sequence && s.phase != Phase.TRIAL_STARTED)
            require(listOfNotNull(s.high, s.stable, s.previous).none { it.id == b.releaseId })
        }
        // If the last promoted slot was damaged, the older verified slot is now the baseline.
        // A later successful update must not discard that good fallback in favor of corrupt bytes.
        val base = s?.let { bestStable(it)?.first } ?: s?.stable
        val ref = Ref(if (base?.slot == "a") "b" else "a", b.manifestHash, b.sequence, b.releaseId)
        write(ref.file(root), snapshot)
        require(checked(ref) == b)
        save(State(ref, Phase.PENDING_UNTRIED, base, s?.previous?.takeUnless { it == base }))
        return true
    }

    private fun bestStable(s: State): Pair<Ref, VerifiedBanner>? {
        for (ref in listOfNotNull(s.stable, s.previous)) {
            val b = try { checked(ref, confirmed = true) } catch (_: Exception) { continue }
            return ref to b
        }
        return null
    }

    @Synchronized fun stable(): Display? =
        recover()?.let(::bestStable)?.let { Display(it.second, false) }

    /** Called only on reaching the actual display, never by a background download or on startup. */
    @Synchronized fun begin(): Display? {
        val s = recover() ?: return null
        if (s.phase != Phase.PENDING_UNTRIED || live != null) return stable()
        val banner = try { checked(s.high) } catch (_: Exception) { return stable() }
        save(s.copy(phase = Phase.TRIAL_STARTED))
        renderedAt = null
        return Display(banner, true).also { live = it }
    }

    @Synchronized fun rendered(display: Display) {
        require(live === display)
        if (renderedAt == null) renderedAt = elapsedMs()
    }

    /** Must be invoked by the holder of the original in-memory display, once. */
    @Synchronized fun finish(display: Display, success: Boolean): Boolean {
        if (live !== display) return false
        live = null
        val s = load() ?: return false
        if (s.phase != Phase.TRIAL_STARTED || s.high.hash != display.banner.manifestHash) return false
        val start = renderedAt
        val healthy = success && start != null && elapsedMs() - start >= TRIAL_MS &&
            try { checked(s.high) == display.banner } catch (_: Exception) { false }
        save(if (healthy) State(s.high, Phase.SETTLED, s.high, bestStable(s)?.first) else s.copy(phase = Phase.SETTLED))
        return healthy
    }

    companion object {
        const val TRIAL_MS = 60_000L
        private val HASH = Regex("[a-f0-9]{64}")
        private val FILE = Regex("[ab]-[a-f0-9]{64}\\.json")
    }
}
