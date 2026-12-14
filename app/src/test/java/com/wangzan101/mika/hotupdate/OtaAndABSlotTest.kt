package com.wangzan101.mika.hotupdate

import com.wangzan101.mika.core.hotupdate.ApkUpdateSlots
import com.wangzan101.mika.core.hotupdate.Ed25519Pure
import com.wangzan101.mika.core.hotupdate.Ed25519Verifier
import com.wangzan101.mika.core.hotupdate.HotUpdateRejected
import com.wangzan101.mika.core.hotupdate.HotUpdateSlotManager
import com.wangzan101.mika.core.hotupdate.Slot
import com.wangzan101.mika.core.hotupdate.SlotPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

/** Real filesystem, actual SHA-256 and Ed25519; Android package inspection is a separate device gate. */
class OtaAndABSlotTest {
    @get:Rule val temp = TemporaryFolder()
    private var now = 123_000L
    private val root by lazy { temp.newFolder("apk-updates") }
    private fun open() = ApkUpdateSlots(root) { now }
    private fun digest(file: File) = Ed25519Verifier.sha256Hex(file.readBytes())
    private fun transfer(content: String) = temp.newFile().apply { writeText(content) }
    private fun stage(file: File, code: Long) = open().stage(file, file.length(), digest(file)) { code }
    private fun boot(code: Long) = open().checkStartupHealth(code) { file, hash -> digest(file) == hash }

    private fun stable(content: String, code: Long): File {
        val staged = stage(transfer(content), code)
        assertEquals(SlotPhase.TRIAL, boot(code).phase)
        now += HotUpdateSlotManager.TRIAL_CRASH_WINDOW_MS + 1
        assertEquals(SlotPhase.STABLE, open().finishStartup(code) { file, hash -> digest(file) == hash }.phase)
        return staged
    }

    @Test fun sameVersionNameHigherVersionCodeTriggersUpdate() {
        assertTrue(isNewerOtaVersion(84, 85))
        assertFalse(isNewerOtaVersion(85, 85))
    }

    @Test fun readyIsAPrivateVerifiedGenerationNotAnInstallation() {
        val src = transfer("v89")
        val staged = stage(src, 89)
        assertTrue(staged.path.startsWith(File(root, "slots/slot_b").path + File.separator))
        assertNotEquals(src, staged)
        assertEquals(staged, stage(src, 89))
        src.writeText("external transfer changed")
        assertEquals("v89", staged.readText())
        // Old version restarted; installer was dismissed or permission not granted.
        assertEquals(Slot.A, boot(88).activeSlot)
        assertEquals(SlotPhase.PENDING_CONFIRM, open().state().phase)
        assertEquals(Slot.B, boot(89).activeSlot)
        assertEquals(SlotPhase.TRIAL, open().state().phase)
    }

    @Test fun failedTransfersAndSignerRejectionDoNotTouchPendingOrStable() {
        val stable = stable("stable", 88)
        val pending = stage(transfer("pending"), 89)
        val before = open().state()
        val src = transfer("broken")
        assertThrows(IllegalArgumentException::class.java) {
            open().stage(src, src.length(), "0".repeat(64)) { error("must not reach archive check") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            open().stage(src, src.length() + 1, digest(src)) { 90 }
        }
        assertThrows(SecurityException::class.java) {
            open().stage(src, src.length(), digest(src)) { throw SecurityException("signer rejected") }
        }
        assertEquals(before, open().state())
        assertEquals("stable", stable.readText())
        assertEquals("pending", pending.readText())
        assertFalse(root.walkTopDown().any { it.name.endsWith(".part") })
    }

    @Test fun corruptStagedCopyAfterRestartNeverBecomesActive() {
        val prev = stable("stable", 88)
        val copy = stage(transfer("candidate"), 89)
        val rejected = digest(copy)
        copy.writeText("tampered")
        val state = open().checkStartupHealth(89) { _, _ -> error("digest must fail first") }
        assertEquals(SlotPhase.STABLE, state.phase)
        assertEquals(digest(prev), state.activeReleaseId)
        assertTrue(rejected in state.disabledReleases)
        assertNull(state.pendingReleaseId)
    }

    @Test fun failedInstalledPackageCheckAndFailedTrialRestoreSameStableSlot() {
        val previous = stable("v88", 88)
        stage(transfer("v89"), 89)
        val refused = open().checkStartupHealth(89) { _, _ -> false }
        assertEquals(digest(previous), refused.activeReleaseId)
        val trial = stage(transfer("v90"), 90)
        val id = digest(trial)
        assertEquals(Slot.A, boot(90).activeSlot)
        assertEquals("trial_busy", assertThrows(HotUpdateRejected::class.java) {
            stage(transfer("v91"), 91)
        }.code)
        now += 61_000L
        val failed = open().finishStartup(90) { _, _ -> throw IllegalStateException("startup check") }
        assertEquals(SlotPhase.STABLE, failed.phase)
        assertEquals(digest(previous), failed.activeReleaseId)
        assertEquals(Slot.B, failed.activeSlot)
        assertTrue(id in open().state().disabledReleases)
        assertEquals("release_disabled", assertThrows(HotUpdateRejected::class.java) {
            stage(transfer("v90"), 90)
        }.code)
    }

    @Test fun crashRestoresPreviousStableBytesExactlyOnce() {
        val previous = stable("v88", 88)
        stage(transfer("v89"), 89)
        assertEquals(Slot.A, boot(89).activeSlot)
        now += 4_000L
        val rollback = boot(89)
        assertEquals(SlotPhase.STABLE, rollback.phase)
        assertEquals(Slot.B, rollback.activeSlot)
        assertEquals(digest(previous), rollback.activeReleaseId)
        assertEquals(rollback, boot(89))
    }

    @Test fun lateRestartAfterEarlyCrashCannotMasqueradeAsHealthyTrial() {
        val previous = stable("v88", 88)
        stage(transfer("v89"), 89)
        assertEquals(SlotPhase.TRIAL, boot(89).phase)
        now += 120_000L // elapsed wall time is not confirmation of uninterrupted startup
        assertEquals(digest(previous), boot(89).activeReleaseId)
    }

    @Test fun corruptionAfterConfirmationReturnsToEarlierKnownGoodArtifact() {
        val earlier = stable("v88", 88)
        val current = stable("v89", 89)
        current.writeText("disk corruption")
        val restored = boot(89)
        assertEquals(Slot.B, restored.activeSlot)
        assertEquals(digest(earlier), restored.activeReleaseId)
        assertEquals(restored, boot(89))
    }

    @Test fun failedAtomicPointerWriteDoesNotPublishCandidateOrDiscardKnownGoodFiles() {
        val previous = stable("v88", 88)
        val pending = stage(transfer("v89"), 89)
        val before = open().state()
        // Real disk failure: the state temp path is a directory. No direct-write fallback.
        assertTrue(File(root, "state.json.tmp").mkdir())
        assertThrows(java.io.IOException::class.java) { stage(transfer("v90"), 90) }
        assertEquals(before, open().state())
        assertEquals("v88", previous.readText())
        assertEquals("v89", pending.readText())
    }

    @Test fun damagedJournalIsNotResetAndLegacySlotsAreNotOverwritten() {
        val legacy = File(root, "slot_b").apply { mkdirs() }
        val old = File(legacy, "keep").apply { writeText("legacy") }
        val journal = File(root, "state.json")
        journal.writeText("""{"activeSlot":"B","activeReleaseId":"legacy"}""")
        val pending = stage(transfer("new"), 89)
        assertTrue(pending.path.contains("slot_a"))
        assertEquals("legacy", old.readText())
        journal.writeText("{")
        assertEquals("state_corrupt", assertThrows(HotUpdateRejected::class.java) {
            stage(transfer("other"), 90)
        }.code)
        assertEquals("{", journal.readText())
        assertTrue(pending.exists())
        assertEquals("legacy", old.readText())
    }

    @Test fun historicalExampleIsNotAReleasePinAndRfc8032VectorStillVerifies() {
        val example = Ed25519Verifier.publicKeyFromBase64(HotUpdateKeys.PINNED_ED25519_PUBLIC_KEY_B64)
        assertFalse(Ed25519Pure.isValidPublicKey(example))
        assertNull(HotUpdateKeys.pinnedPublicKey())
        // RFC 8032 §7.1 TEST 1, public values only. No test signing key or key generation.
        val signature = hex("e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
            "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b")
        assertTrue(Ed25519Pure.verify(byteArrayOf(), signature, rfcPublicKey()))
        assertFalse(Ed25519Pure.verify(byteArrayOf(1), signature, rfcPublicKey()))
        assertFalse(Ed25519Pure.isValidPublicKey(ByteArray(32).also { it[0] = 1 }))
        assertThrows(IllegalArgumentException::class.java) {
            Ed25519Verifier.publicKeyFromBase64(Base64.getEncoder().encodeToString(ByteArray(12) + rfcPublicKey()))
        }
    }

    @Test fun builtinFallbackNeverServesUnsignedLegacyFiles() {
        val dir = temp.newFolder("resource-fallback")
        val old = File(dir, "slot_a/config/runtime.json")
        assertTrue(old.parentFile!!.mkdirs())
        old.writeText("{}")
        val manager = HotUpdateSlotManager(dir, rfcPublicKey())
        assertEquals("builtin", manager.checkStartupHealth().activeReleaseId)
        assertEquals("no_active_resources", assertThrows(HotUpdateRejected::class.java) {
            manager.activeDir()
        }.code)
        assertEquals("{}", old.readText())
    }

    @Test fun resourceManifestWithWrongSignatureNeverPublishesAFile() {
        val resourceDir = temp.newFolder("resources")
        val manager = HotUpdateSlotManager(resourceDir, rfcPublicKey())
        val payload = "{}".toByteArray()
        val sha = Ed25519Verifier.sha256Hex(payload)
        val manifest = """{"releaseId":"bad","publishedAtMs":1,"items":[{"kind":"config","name":"runtime",
            "path":"config/runtime.json","sha256":"$sha"}],"signature":"AA=="}"""
        assertEquals("bad_signature", assertThrows(HotUpdateRejected::class.java) {
            manager.stage(manifest, mapOf("config/runtime.json" to payload))
        }.code)
        assertEquals(Slot.A, manager.state().activeSlot)
        assertTrue(resourceDir.listFiles().orEmpty().isEmpty())
    }

    private fun rfcPublicKey() = hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
