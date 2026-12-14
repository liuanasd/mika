package com.wangzan101.mika.core.hotupdate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Journal lifecycle only. No signing keys, network or device-state dependencies. */
class ResourceColdStartTest {
    @get:Rule val temp = TemporaryFolder()
    private val root by lazy { temp.newFolder("resources") }
    private var now = 100_000L
    private val reasons = mutableListOf<String>()
    private fun open() = FileSlotStore(root, { now }, { _, reason -> reasons += reason },
        archiveRejectedResources = true)
    private fun valid(dir: File, digest: String) =
        Ed25519Verifier.sha256Hex(File(dir, "content").readBytes()) == digest

    private fun prepare(bytes: String) {
        val digest = Ed25519Verifier.sha256Hex(bytes.toByteArray())
        open().stage(digest) { File(it, "content").writeText(bytes) }
        assertEquals(SlotPhase.TRIAL, open().activate(::valid).phase)
    }

    @Test fun lateReopenCannotConfirmAnInterruptedResourceTrial() {
        prepare("previous")
        now += HotUpdateSlotManager.TRIAL_CRASH_WINDOW_MS + 1
        val stable = open().outcome(true, ::valid)
        assertEquals(SlotPhase.STABLE, stable.phase)
        prepare("next")
        // The process left no finish record. Valid bytes and a long wall-clock gap
        // do not prove that it ran successfully for the required time.
        val trial = open().state()
        now += 8 * 60 * 60 * 1000L
        val restarted = open()
        val restored = restarted.startup(::valid)
        assertEquals(stable.activeReleaseId, restored.activeReleaseId)
        assertEquals(stable.activeGeneration, restored.activeGeneration)
        assertEquals("previous", File(restarted.active(restored), "content").readText())
        assertTrue(trial.activeReleaseId in restored.disabledReleases)
        assertEquals(restored, open().startup(::valid))
        assertEquals(listOf("unconfirmed_startup"), reasons)
    }

    @Test fun aRecordedHealthyResourceTrialSurvivesReopen() {
        prepare("verified")
        now += HotUpdateSlotManager.TRIAL_CRASH_WINDOW_MS + 1
        val confirmed = open().outcome(true, ::valid)
        assertEquals(SlotPhase.STABLE, confirmed.phase)
        assertEquals(confirmed, open().startup(::valid))
        assertTrue(reasons.isEmpty())
    }
}
