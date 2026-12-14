package com.wangzan101.mika.hotupdate

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class BannerJournalTest {
    @get:Rule val temp = TemporaryFolder()
    private val root by lazy { temp.newFolder("status-banner-v2") }
    private var uptime = 9_000L
    private var seconds: LongRange? = BannerFixture.NOW..BannerFixture.NOW
    private fun open() = BannerJournal(root, BannerFixture.verifier(time = BannerTime { seconds })) { uptime }
    private fun stable(n: Long) {
        val store = open()
        assertTrue(store.stage(BannerFixture.envelope(n)))
        val trial = requireNotNull(store.begin())
        assertTrue(trial.trial)
        store.rendered(trial)
        uptime += BannerJournal.TRIAL_MS
        assertTrue(store.finish(trial, true))
        assertFalse(store.finish(trial, true))
        assertEquals(n, open().begin()?.banner?.sequence)
    }

    @Test fun newProcessOnlyRollsBackAnActualTrialWithoutLoweringTheWatermark() {
        stable(41)
        val candidate = BannerFixture.envelope(42)
        assertTrue(open().stage(candidate))
        repeat(3) {
            assertFalse(open().stage(candidate))
            assertEquals(41L, open().stable()?.banner?.sequence)
        }
        val owner = open()
        val trial = requireNotNull(owner.begin())
        assertTrue(trial.trial)
        assertEquals(42L, trial.banner.sequence)
        assertFalse(requireNotNull(owner.begin()).trial)
        owner.rendered(trial)
        uptime += 70_000
        val replacement = open()
        assertFalse(replacement.finish(trial, true))
        assertEquals(41L, replacement.begin()?.banner?.sequence)
        assertFalse(owner.finish(trial, true))
        assertFalse(replacement.stage(candidate))
        assertThrows(Exception::class.java) { replacement.stage(BannerFixture.envelope(41)) }
        assertThrows(Exception::class.java) { replacement.stage(BannerFixture.envelope(42) { " $it" }) }
        assertEquals(41L, open().stable()?.banner?.sequence)
        stable(43)
    }

    @Test fun earlyAbsentFailedAndCorruptRenderNeverBecomeStable() {
        stable(41)
        for (n in 42L..45L) {
            val store = open()
            store.stage(BannerFixture.envelope(n))
            val trial = requireNotNull(store.begin())
            if (n != 42L) store.rendered(trial)
            uptime += if (n == 43L) 59_999 else 60_000
            if (n == 44L) root.listFiles()!!.single { it.name.contains(trial.banner.manifestHash) }.writeText("bad")
            assertFalse(store.finish(trial, n != 45L))
            assertEquals(41L, open().stable()?.banner?.sequence)
            assertFalse(store.stage(BannerFixture.envelope(n)))
        }
    }

    @Test fun timeIsRecheckedBeforeRenderAndAtCommit() {
        val store = open()
        val data = BannerFixture.envelope()
        store.stage(data)
        seconds = null
        assertNull(open().begin())
        seconds = BannerFixture.NOW..BannerFixture.NOW
        val trial = requireNotNull(store.begin())
        assertTrue(trial.trial)
        store.rendered(trial)
        uptime += 60_000
        seconds = 1797203600L..1797203600L
        assertFalse(store.finish(trial, true))
        seconds = BannerFixture.NOW..BannerFixture.NOW
        assertFalse(store.stage(data))
        assertNull(store.begin())
    }

    @Test fun badStableResourceFallsBackToPreviousVerifiedGeneration() {
        stable(41)
        stable(42)
        val newer = requireNotNull(open().stable()).banner
        root.listFiles()!!.single { it.name.contains(newer.manifestHash) }.writeText("{}")
        assertEquals(41L, open().stable()?.banner?.sequence)
        assertThrows(Exception::class.java) { open().stage(BannerFixture.envelope(41)) }
        stable(43)
        val latest = requireNotNull(open().stable()).banner
        root.listFiles()!!.single { it.name.contains(latest.manifestHash) }.writeText("{}")
        assertEquals(41L, open().stable()?.banner?.sequence)
        seconds = null
        assertNull(open().stable())
    }

    @Test fun failedPublicationAndWrongOrMissingStateDoNotOverwriteKnownGoodFiles() {
        stable(41)
        val journal = File(root, "state.json")
        val stable = journal.readBytes()
        val data = BannerFixture.envelope(42)
        val outside = temp.newFile().also { it.writeText("preserved") }
        val link = File(root, "state.json.tmp")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        assertThrows(Exception::class.java) { open().stage(data) }
        assertEquals("preserved", outside.readText())
        assertArrayEquals(stable, journal.readBytes())
        assertEquals(41L, open().stable()?.banner?.sequence)
        assertTrue(link.delete())
        journal.writeText("{")
        assertThrows(Exception::class.java) { open().stage(data) }
        assertTrue(journal.delete())
        assertThrows(Exception::class.java) { open().stage(data) }
    }
}
