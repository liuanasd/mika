package com.wangzan101.mika.cap.phone

import com.wangzan101.mika.about.ApkIntegrity
import com.wangzan101.mika.about.ApkRejected
import com.wangzan101.mika.cap.phone.a11y.ChangeWait
import com.wangzan101.mika.cap.phone.a11y.ScreenFocusGuard
import com.wangzan101.mika.cap.phone.display.VirtualDisplayProfile
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OptimizationAndroidUnitTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun virtualDisplayDownscalesIqoo11STo720x1600AndLean540x1200() {
        // iQOO 11S physical metrics: 1440x3200 @ 560dpi
        val std = VirtualDisplayProfile.forDevice(1440, 3200, 560, ultraLean = false)
        assertEquals(720, std.width)
        assertEquals(1600, std.height)
        assertTrue("DPI should be in 240..320, got ${std.dpi}", std.dpi in 240..320)

        val lean = VirtualDisplayProfile.forDevice(1440, 3200, 560, ultraLean = true)
        assertEquals(540, lean.width)
        assertEquals(1200, lean.height)
        assertTrue("DPI should be in 240..320, got ${lean.dpi}", lean.dpi in 240..320)
    }

    @Test fun focusGuardHealsLostTopActivityAndConsecutiveIdenticalFrames() = runTest {
        var topPkg: String? = "com.launcher"
        var relaunches = 0
        val events = mutableListOf<Pair<String, Boolean>>()
        val guard = ScreenFocusGuard(
            displayAlive = { it == 7 },
            topPackageOnDisplay = { topPkg },
            relaunchTarget = { _, pkg ->
                relaunches++
                topPkg = pkg
                true
            },
            onSelfHealEvent = { kind, ok -> events += kind to ok },
        )

        // Dead display detected
        assertEquals(ScreenFocusGuard.CheckOutcome.DISPLAY_DEAD, guard.ensureReadyBeforeAction(99, "com.target"))

        // Lost focus (launcher instead of target) -> auto-healed
        assertEquals(ScreenFocusGuard.CheckOutcome.HEALED, guard.ensureReadyBeforeAction(7, "com.target"))
        assertEquals(1, relaunches)
        assertEquals("com.target", topPkg)
        assertEquals("focus_lost" to true, events.last())

        // Ready on next check
        assertEquals(ScreenFocusGuard.CheckOutcome.READY, guard.ensureReadyBeforeAction(7, "com.target"))

        // 2 consecutive identical frame hashes -> auto-heals & signals retry
        val frozenHash = ScreenFocusGuard.hashLumaGrid(IntArray(64) { 128 })
        assertFalse(guard.onPostActionFrame(7, "com.target", frozenHash, changed = false))
        assertTrue(guard.onPostActionFrame(7, "com.target", frozenHash, changed = false))
        assertEquals(2, relaunches)
        assertEquals("identical_frame_streak" to true, events.last())
        assertEquals(2, guard.healSuccesses.get())
    }

    @Test fun fastChangeWaitPollsEvery60msAndCapsAt650ms() = runTest {
        val before = IntArray(288) { 200 }
        val after = IntArray(288) { 20 }
        var now = 0L
        val polls = mutableListOf<Long>()
        val unchanged = ChangeWait.awaitStableChange(
            now = { now },
            sleep = { polls += it; now += it },
            frame = { before },
            quietForMs = { 1_000L },
            treeChanged = { false },
            beforeFrame = before,
            pollMs = ChangeWait.FAST_POLL_MS,
            capMs = ChangeWait.FAST_CAP_MS,
        )
        assertFalse(unchanged)
        assertEquals(650L, now)
        assertEquals(List(10) { 60L } + 50L, polls)

        // Frame diff triggers fast return
        now = 0L
        val changed = ChangeWait.awaitStableChange(
            now = { now },
            sleep = { now += it },
            frame = { if (now < 200L) before else after },
            quietForMs = { 1_000L },
            treeChanged = { false },
            beforeFrame = before,
            pollMs = ChangeWait.FAST_POLL_MS,
            capMs = ChangeWait.FAST_CAP_MS,
        )
        assertTrue(changed)
        assertEquals(300L, now)
    }

    @Test fun layerBApkStrictVerificationRejectsMissingOrBadSha256() {
        val apk = temp.newFile("update.apk").apply { writeBytes("fake-apk-payload".toByteArray()) }
        val validDigest = "sha256:${ApkIntegrity.sha256(apk.readBytes())}"
        ApkIntegrity.verifyStrict(apk, apk.length(), validDigest)

        // Missing digest MUST be rejected
        try {
            ApkIntegrity.verifyStrict(apk, apk.length(), null)
            throw AssertionError("Missing SHA-256 must be rejected")
        } catch (e: ApkRejected) {
            assertEquals(ApkRejected.Reason.Corrupt, e.reason)
        }

        // Tampered APK MUST be rejected
        apk.writeBytes("tampered-apk-payload".toByteArray())
        try {
            ApkIntegrity.verifyStrict(apk, null, validDigest)
            throw AssertionError("Tampered APK must be rejected")
        } catch (e: ApkRejected) {
            assertEquals(ApkRejected.Reason.Corrupt, e.reason)
        }
    }

    @Test fun modelBatchProberTestsAllModelsAndSupportsRetryFailedOnly() = runTest {
        var now = 1000L
        val prober = com.wangzan101.mika.settings.ModelBatchProber(
            io = kotlinx.coroutines.Dispatchers.Unconfined,
            maxConcurrency = 2,
            timeoutMs = 5_000L,
            clockMs = { now += 50L; now },
        )
        val candidates = listOf(
            com.wangzan101.mika.settings.ModelProbeItem("p1", "LiteLLM", "model-ok"),
            com.wangzan101.mika.settings.ModelProbeItem("p1", "LiteLLM", "model-notools"),
            com.wangzan101.mika.settings.ModelProbeItem("p2", "OpenAI", "model-fail"),
        )
        val verified = mutableListOf<Pair<String, String>>()
        var failFixed = false
        prober.start(
            scope = this,
            candidates = candidates,
            probe = { _, mid ->
                when (mid) {
                    "model-ok" -> com.wangzan101.mika.settings.ProbeResult.ToolCalled
                    "model-notools" -> com.wangzan101.mika.settings.ProbeResult.NoToolCall
                    else -> if (failFixed) com.wangzan101.mika.settings.ProbeResult.ToolCalled
                    else com.wangzan101.mika.settings.ProbeResult.Failed(com.wangzan101.mika.core.model.ModelError.Auth())
                }
            },
            onVerified = { pid, mid -> verified += pid to mid },
        )
        val first = prober.state.value
        assertFalse(first.running)
        assertEquals(3, first.total)
        assertEquals(1, first.okCount)
        assertEquals(1, first.noToolsCount)
        assertEquals(1, first.failedCount)
        assertEquals(listOf("p1" to "model-ok", "p1" to "model-notools"), verified)

        // Retry only failed item -> now passes!
        failFixed = true
        prober.start(
            scope = this,
            candidates = candidates,
            onlyFailed = true,
            probe = { _, _ -> com.wangzan101.mika.settings.ProbeResult.ToolCalled },
            onVerified = { pid, mid -> verified += pid to mid },
        )
        val second = prober.state.value
        assertEquals(2, second.okCount)
        assertEquals(0, second.failedCount)
        assertEquals("p2" to "model-fail", verified.last())
    }
}
