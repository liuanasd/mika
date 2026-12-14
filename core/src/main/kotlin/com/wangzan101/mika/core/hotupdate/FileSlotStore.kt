package com.wangzan101.mika.core.hotupdate

import com.wangzan101.mika.core.workspace.AtomicFiles
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared storage engine, not a shared trust domain. Resource and APK slots have different private
 * roots and validators. Each publication is ONE atomic state.json rename. Until then even an
 * interrupted replacement of a pending candidate leaves every previously referenced file intact.
 * Only our own UUID generations are collected; never remove pre-migration slot_a/slot_b or user data.
 */
internal class FileSlotStore(
    private val root: File,
    private val clock: () -> Long,
    private val onRollback: (String, String) -> Unit,
    private val archiveRejectedResources: Boolean = false,
) {
    private val stateFile = File(root, "state.json")
    private val lock = locks.computeIfAbsent(root.canonicalPath) { Any() }

    // Mika's update services run in one process. Also serialize separate managers opened on restart.
    fun <T> locked(block: (HotUpdateState) -> T): T = synchronized(lock) { block(load()) }

    fun state() = locked { it }

    private fun slotName(slot: Slot) = if (slot == Slot.A) "slot_a" else "slot_b"
    private fun generations(slot: Slot) = File(root, "slots/${slotName(slot)}")

    fun directory(slot: Slot, generation: String?): File {
        return if (generation == null) File(root, slotName(slot)) // existing Layer-A layout
        else File(generations(slot), generation)
    }

    fun active(s: HotUpdateState) = directory(s.activeSlot, s.activeGeneration)
    fun pending(s: HotUpdateState) = directory(s.activeSlot.other(), s.pendingGeneration)

    fun stage(id: String, prepareAndVerify: (File) -> Unit): HotUpdateState = locked { s ->
        if (s.phase == SlotPhase.TRIAL) throw HotUpdateRejected("trial_busy", "Previous trial has not settled")
        if (id in s.disabledReleases) throw HotUpdateRejected("release_disabled", "Release was disabled")
        if (id == s.activeReleaseId || id == "builtin") throw HotUpdateRejected("release_active", "Already active")
        val generation = UUID.randomUUID().toString()
        val ready = directory(s.activeSlot.other(), generation)
        val tmp = File(ready.parentFile, "$generation.part")
        check(!Files.isSymbolicLink(File(root, "slots").toPath()) &&
            !Files.isSymbolicLink(tmp.parentFile!!.toPath())) { "Not a private slot directory" }
        check(tmp.mkdirs())
        try {
            prepareAndVerify(tmp)
            Files.move(tmp.toPath(), ready.toPath(), ATOMIC_MOVE)
            save(s.copy(pendingReleaseId = id, pendingGeneration = generation, phase = SlotPhase.PENDING_CONFIRM))
        } finally {
            if (tmp.exists()) discard(tmp)
        }
    }

    /** Verify again from disk, including the application's startup validator, BEFORE serving bytes. */
    fun activate(validate: (File, String) -> Boolean): HotUpdateState = locked { s ->
        val id = s.pendingReleaseId ?: throw HotUpdateRejected("no_pending_update", "Nothing staged")
        if (!passes { validate(pending(s), id) }) {
            val unchanged = save(s.copy(
                pendingReleaseId = null, pendingGeneration = null, phase = SlotPhase.STABLE,
                disabledReleases = s.disabledReleases + id,
            ), rejected = pending(s))
            report(id, "invalid_config")
            return@locked unchanged
        }
        save(s.copy(
            activeSlot = s.activeSlot.other(), activeReleaseId = id, activeGeneration = s.pendingGeneration,
            previousSlot = s.activeSlot, previousReleaseId = s.activeReleaseId, previousGeneration = s.activeGeneration,
            pendingReleaseId = null, pendingGeneration = null, phase = SlotPhase.TRIAL,
            activatedAtMs = clock(), consecutiveInitFailures = 0,
        ))
    }

    fun startup(
        validate: (File, String) -> Boolean,
        requireCleanTrial: Boolean = false,
        checkStable: Boolean = true,
    ): HotUpdateState = locked { s ->
        if (s.phase == SlotPhase.STABLE && checkStable && s.activeReleaseId != "builtin" &&
            !passes { validate(active(s), s.activeReleaseId) }
        ) {
            if (s.previousSlot == null) throw HotUpdateRejected("invalid_active", "No valid fallback")
            return@locked rollback("startup_self_check")
        }
        if (s.phase != SlotPhase.TRIAL) return@locked s
        when {
            clock() - s.activatedAtMs <= HotUpdateSlotManager.TRIAL_CRASH_WINDOW_MS ->
                rollback("crash_within_60s")
            requireCleanTrial -> rollback("unconfirmed_startup")
            !passes { validate(active(s), s.activeReleaseId) } -> rollback("startup_self_check")
            else -> s
        }
    }

    fun outcome(success: Boolean, validate: (File, String) -> Boolean): HotUpdateState = locked { s ->
        if (s.phase != SlotPhase.TRIAL) return@locked s
        val failures = if (success) 0 else s.consecutiveInitFailures + 1
        when {
            failures >= HotUpdateSlotManager.MAX_CONSECUTIVE_INIT_FAILURES -> rollback("consecutive_init_failures")
            success && clock() - s.activatedAtMs >= HotUpdateSlotManager.TRIAL_CRASH_WINDOW_MS ->
                if (passes { validate(active(s), s.activeReleaseId) }) {
                    save(s.copy(phase = SlotPhase.STABLE, consecutiveInitFailures = 0))
                } else rollback("startup_self_check")
            failures != s.consecutiveInitFailures -> save(s.copy(consecutiveInitFailures = failures))
            else -> s
        }
    }

    fun rollback(reason: String): HotUpdateState = locked { s ->
        val previous = s.previousSlot ?: return@locked s
        val rolled = save(s.copy(
            activeSlot = previous, activeReleaseId = s.previousReleaseId ?: "builtin",
            activeGeneration = s.previousGeneration, previousGeneration = null,
            previousSlot = null, previousReleaseId = null, pendingReleaseId = null, pendingGeneration = null,
            phase = SlotPhase.STABLE, activatedAtMs = 0, consecutiveInitFailures = 0,
            disabledReleases = s.disabledReleases + s.activeReleaseId,
        ), rejected = active(s))
        report(s.activeReleaseId, reason)
        rolled
    }

    private fun report(id: String, reason: String) { runCatching { onRollback(id, reason) } }

    private fun passes(check: () -> Boolean) = try { check() } catch (_: Exception) { false }

    private fun load(): HotUpdateState {
        if (!stateFile.exists()) return HotUpdateState()
        // Do not treat an unreadable/corrupt journal as a fresh install and erase a known-good slot.
        val s = try { json.decodeFromString<HotUpdateState>(stateFile.readText()) } catch (_: Exception) {
            throw HotUpdateRejected("state_corrupt", "Unreadable slot state")
        }
        if (listOfNotNull(s.activeGeneration, s.previousGeneration, s.pendingGeneration).any { !generation.matches(it) } ||
            (s.phase == SlotPhase.PENDING_CONFIRM) != (s.pendingReleaseId != null) ||
            (s.phase == SlotPhase.TRIAL && s.previousSlot == null) || s.previousSlot == s.activeSlot ||
            (s.previousSlot == null) != (s.previousReleaseId == null)
        ) throw HotUpdateRejected("state_corrupt", "Inconsistent slot state")
        return s
    }

    private fun save(s: HotUpdateState, rejected: File? = null): HotUpdateState {
        check(AtomicFiles.write(stateFile, json.encodeToString(s), durable = true))
        // The rollback has already committed. Archive only failed resource generations, never APKs.
        if (archiveRejectedResources && rejected != null && generation.matches(rejected.name)) {
            runCatching {
                val dir = File(root, "archive")
                dir.mkdirs()
                Files.move(rejected.toPath(), File(dir, rejected.name).toPath(), ATOMIC_MOVE)
            }
        }
        val keep = setOfNotNull(s.activeGeneration, s.pendingGeneration, s.previousGeneration)
        for (slot in Slot.entries) {
            val parent = generations(slot)
            if (Files.isSymbolicLink(File(root, "slots").toPath()) || Files.isSymbolicLink(parent.toPath())) continue
            parent.listFiles()?.forEach { file ->
                val id = file.name.removeSuffix(".part")
                if (generation.matches(id) && id !in keep) discard(file)
            }
        }
        return s
    }

    private fun discard(dir: File) {
        // Only generated app-private trees. Do not follow symlinks, even in a damaged slot.
        runCatching {
            Files.walk(dir.toPath()).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    companion object {
        private val locks = ConcurrentHashMap<String, Any>()
        private val generation = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}
