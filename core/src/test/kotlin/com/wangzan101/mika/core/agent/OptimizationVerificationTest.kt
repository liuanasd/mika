package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.device.shell.ShizukuHeartbeat
import com.wangzan101.mika.core.hotupdate.Ed25519Verifier
import com.wangzan101.mika.core.hotupdate.HotUpdateItem
import com.wangzan101.mika.core.hotupdate.HotUpdateManifest
import com.wangzan101.mika.core.hotupdate.HotUpdateRejected
import com.wangzan101.mika.core.hotupdate.HotUpdateSlotManager
import com.wangzan101.mika.core.hotupdate.Slot
import com.wangzan101.mika.core.hotupdate.SlotPhase
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.TokenEstimate
import com.wangzan101.mika.core.screen.uistate.ScreenFamily
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import com.wangzan101.mika.core.screen.uistate.ScreenSession
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.Surface
import com.wangzan101.mika.core.screen.uistate.UiElement
import com.wangzan101.mika.core.screen.uistate.UiTreeJson
import com.wangzan101.mika.core.screen.uistate.UiTreeNode
import com.wangzan101.mika.core.screen.uistate.UiWindowTree
import com.wangzan101.mika.core.screen.visual.Shots
import com.wangzan101.mika.core.telemetry.TelemetryClient
import com.wangzan101.mika.core.telemetry.TelemetryDiskQueue
import com.wangzan101.mika.core.telemetry.TelemetryEvent
import com.wangzan101.mika.core.telemetry.TelemetrySanitizer
import com.wangzan101.mika.core.testing.TOOLS
import com.wangzan101.mika.core.tool.FakeScreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OptimizationVerificationTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun uiTreePruningRemovesEmptyContainersAndEnforces1500CharCap() {
        val noisyChildren = (1..80).map { i ->
            UiTreeNode(
                role = "FrameLayout",
                bounds = listOf(0, i * 10, 999, i * 10 + 9),
                children = listOf(
                    UiTreeNode(
                        role = "LinearLayout",
                        bounds = listOf(0, i * 10, 999, i * 10 + 9),
                        children = listOf(
                            // Invisible/zero-size empty junk
                            UiTreeNode("View", bounds = listOf(0, 0, 0, 0)),
                            UiTreeNode("FrameLayout", bounds = listOf(10, 10, 50, 50)),
                            UiTreeNode(
                                role = "Button",
                                bounds = listOf(10, i * 10, 300, i * 10 + 9),
                                ref = "@e$i",
                                text = "Item $i",
                                clickable = true,
                            ),
                        ),
                    ),
                ),
            )
        }
        val root = UiTreeNode("ViewGroup", bounds = listOf(0, 0, 999, 999), children = noisyChildren)
        val snap = ScreenSnapshot(
            snapshotId = "s1",
            packageName = "com.example.shop",
            elements = emptyList(),
            width = 720,
            height = 1600,
            windows = listOf(UiWindowTree(1, "application", 0, "Shop", "com.example.shop", true, true, listOf(root))),
        )
        val fullJson = UiTreeJson.windows(snap).toString()
        val compactJson = UiTreeJson.compactWindows(snap).toString()
        assertTrue("Expected baseline tree to be large, got ${fullJson.length}", fullJson.length > 5_000)
        assertTrue("Compact tree exceeded 1500 chars: ${compactJson.length}", compactJson.length <= UiTreeJson.MAX_TREE_CHARS)
        assertTrue("Compact tree should still preserve interactive refs", compactJson.contains("@e1"))
        assertFalse("Empty FrameLayout wrappers should be collapsed", compactJson.contains("FrameLayout"))
    }

    @Test fun tokenReductionMeets60PercentPerStepAnd50PercentLongTaskTargets() {
        val bigScreenJson = """{"ok":true,"snapshotId":"sN","currentApp":"com.example.app","elements":[""" +
            (1..30).joinToString(",") { i -> """{"ref":"@e$i","role":"Button","name":"操作按钮项目编号$i","center":{"x":500,"y":${i * 30}}}""" } +
            """],"tree":"${"a".repeat(2200)}"}"""
        val compactScreenJson = """{"ok":true,"snapshotId":"sN","currentApp":"com.example.app","elements":[""" +
            (1..12).joinToString(",") { i -> """{"ref":"@e$i","role":"Button","name":"按钮$i","center":{"x":500,"y":${i * 30}}}""" } +
            """]}"""

        val baselineCompressor = ContextCompressor(TOOLS)
        val leanCompressor = ContextCompressor(
            TOOLS,
            keepRecent = ContextCompressor.LEAN_KEEP_RECENT,
            structured = true,
            diffScreens = true,
            triggerOverride = ContextCompressor.LEAN_TRIGGER_TOKENS,
            foldEvery = ContextCompressor.LEAN_FOLD_EVERY,
            slidingWindowImages = ContextCompressor.DEFAULT_SLIDING_WINDOW_IMAGES,
            screenPruneWindow = ContextCompressor.LEAN_SCREEN_PRUNE_WINDOW,
        )

        val baselineHistory = mutableListOf(Message(Role.User, listOf(Part.Text("完成一个 15 步的长任务")), Author.User))
        val leanHistory = mutableListOf(Message(Role.User, listOf(Part.Text("完成一个 15 步的长任务")), Author.User))

        var baselineTotal = 0L
        var leanTotal = 0L
        val steps = 15
        for (step in 1..steps) {
            val callId = "c$step"
            baselineHistory += Message(Role.Assistant, listOf(Part.ToolCall(callId, "phone_observe", "{}")), Author.Mika)
            baselineHistory += Message(
                Role.Tool,
                listOf(
                    Part.ToolResult(callId, bigScreenJson, isError = false),
                    Part.Image("x".repeat(200), "image/png", 1440, 3200, screenshotId = step),
                ),
                Author.Mika,
            )

            leanHistory += Message(Role.Assistant, listOf(Part.ToolCall(callId, "phone_observe", "{}")), Author.Mika)
            leanHistory += Message(
                Role.Tool,
                listOf(
                    Part.ToolResult(callId, compactScreenJson, isError = false),
                    Part.Image("x".repeat(200), "image/jpeg", 720, 1600, screenshotId = step),
                ),
                Author.Mika,
            )

            val bOut = baselineCompressor.compress(baselineHistory, contextTokens = 128_000)
            val lOut = leanCompressor.compress(leanHistory, contextTokens = 128_000)

            // Sawtooth sliding window: strictly <= 2 frames (compacts back to 1 frame at compaction boundaries to preserve KV prompt cache).
            val leanImageCount = lOut.messages.sumOf { m -> m.parts.count { it is Part.Image } }
            assertTrue("Expected <= 2 images in sliding window, got $leanImageCount", leanImageCount <= ContextCompressor.MAX_SLIDING_WINDOW_IMAGES)
            if (lOut.rewritten) {
                assertTrue("Compacted base must trim back to <= 1 image, got $leanImageCount", leanImageCount <= ContextCompressor.DEFAULT_SLIDING_WINDOW_IMAGES)
            }

            baselineTotal += TokenEstimate.of(bOut.messages)
            leanTotal += TokenEstimate.of(lOut.messages)
        }

        val baselineAvg = baselineTotal.toDouble() / steps
        val leanAvg = leanTotal.toDouble() / steps
        val reductionPct = (1.0 - leanAvg / baselineAvg) * 100.0
        assertTrue("Expected >= 60% per-step token reduction, got ${"%.1f".format(reductionPct)}% (base=$baselineAvg, lean=$leanAvg)", reductionPct >= 60.0)
        // 前缀持久化 1↔2 帧锯齿滑动窗口均摊约 1.5 帧（~4350 tokens/步），确保不逐轮重裁破坏 Prompt Cache。
        assertTrue("Expected avg input tokens/step <= 4600, got $leanAvg", leanAvg <= 4_600.0)
        assertTrue("Expected >= 50% total long-task token reduction, got ${"%.1f".format(reductionPct)}%", (1.0 - leanTotal.toDouble() / baselineTotal) >= 0.50)
    }

    @Test fun parallelCaptureDegradesToVisionOnlyWhenTreeTimesOut() = runTest {
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        val slowTreeScreen = object : ScreenPort by FakeScreen() {
            override suspend fun snapshot(): ScreenSnapshot {
                delay(5_000L) // Exceeds 2.5s capture timeout
                return ScreenSnapshot("s-late", "com.slow", emptyList(), 720, 1600)
            }
            override suspend fun screenshotPng(): ByteArray {
                delay(50L)
                return fakeJpeg
            }
        }
        val surface = Surface(ScreenFamily("phone", "p"), slowTreeScreen, { it }, "package")
        val session = ScreenSession(
            surface = surface,
            stableRefs = false,
            visionEnabled = true,
            recordFrames = true,
            lastRead = { null },
            shots = Shots(),
            adaptiveVision = true,
        )
        val result = session.observe(withImage = true)
        assertEquals("vision_only", result.content["captureDegraded"]?.jsonPrimitive?.content)
        assertNotNull("Pure-vision fallback must attach screenshot", result.image)
    }

    @Test fun shizukuHeartbeatRecoversTransientDisconnectsWithBackoff() = runTest {
        var probes = 0
        var reconnects = 0
        val events = mutableListOf<Triple<String, Boolean, Int>>()
        val hb = ShizukuHeartbeat(
            scope = backgroundScope,
            isWanted = { true },
            probe = {
                probes++
                // Dead until 2nd reconnect attempt succeeds
                reconnects >= 2
            },
            reconnect = {
                reconnects++
                reconnects >= 2
            },
            onEvent = { ev, ok, attempt -> events += Triple(ev, ok, attempt) },
            sleep = { /* virtual instant */ },
        )
        assertTrue(hb.checkOnce())
        assertEquals(2, hb.reconnectAttempts.get())
        assertEquals(1, hb.reconnectSuccesses.get())
        assertEquals(2, events.size)
        assertTrue(events.last().second)
    }

    @Test fun telemetryPrivacySizeLimitsOfflineQueueAndHttpFlush() = runTest {
        val dirty = TelemetryEvent(
            runId = "run-1",
            seq = 1,
            eventType = TelemetryEvent.TYPE_STEP,
            tsMs = 1_700_000_000_000L,
            goal = "请帮我输入验证码 839201 和银行卡 6222021234567890123 登录 sk-secret1234567890 超过八十字符截断测试".repeat(2),
            appPackage = "com.example.bank",
            siteDomain = "https://Pay.Example.COM/secret/path?token=abc",
            step = 5,
            inputTokens = 2800,
            outputTokens = 160,
        )
        val clean = TelemetrySanitizer.sanitize(dirty)
        assertFalse(clean.goal.contains("839201"))
        assertFalse(clean.goal.contains("6222021234567890123"))
        assertFalse(clean.goal.contains("sk-secret1234567890"))
        assertTrue(clean.goal.length <= 80)
        assertEquals("pay.example.com", clean.siteDomain)
        assertEquals("com.example.bank", clean.appPackage)
        val stepBytes = clean.toCompactJson().toByteArray(Charsets.UTF_8).size
        assertTrue("Single step telemetry exceeded 1KB: $stepBytes", stepBytes <= 1024)
        assertTrue("100 steps telemetry exceeded 50KB: ${stepBytes * 100}", stepBytes * 100 < 50 * 1024)

        // Disk queue cap = 500 & batch <= 20 items / <= 64KB
        val q = TelemetryDiskQueue(temp.newFile("queue.jsonl"))
        repeat(520) { i ->
            q.enqueue(clean.copy(eventId = "ev-$i", seq = i))
        }
        assertEquals(500, q.size())
        val firstBatch = q.peekBatch()
        assertEquals(20, firstBatch.size)

        // End-to-end HTTP batch flush with dedicated X-Monitor-Key -> 0% loss
        val server = MockWebServer()
        server.start()
        try {
            val q2 = TelemetryDiskQueue(temp.newFile("queue2.jsonl"))
            repeat(5) { i -> q2.enqueue(clean.copy(eventId = "flush-$i", seq = i)) }
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"accepted":5}"""))
            val client = TelemetryClient(
                baseUrlProvider = { server.url("/mika-monitor").toString().trimEnd('/') },
                apiKeyProvider = { "dedicated-monitor-key-xyz" },
                queue = q2,
                scope = backgroundScope,
                initialBackoffMs = 1L,
            )
            assertTrue(client.flushQueueViaHttp())
            assertEquals(0, q2.size())
            val req = server.takeRequest()
            assertEquals("/mika-monitor/api/ingest", req.path)
            assertEquals("dedicated-monitor-key-xyz", req.getHeader(TelemetryClient.HEADER_MONITOR_KEY))
            client.close()
        } finally {
            server.shutdown()
        }
    }

    @Test fun hotUpdateEd25519VerificationAndAutoRollbackOnCrashOrFailures() {
        val kp = Ed25519Verifier.generateKeyPair()
        var now = 1_000_000L
        val rollbacks = mutableListOf<Pair<String, String>>()
        val mgr = HotUpdateSlotManager(
            rootDir = temp.newFolder("hotupdate"),
            pinnedPublicKey = kp.publicKey,
            clock = { now },
            onRollback = { rel, reason -> rollbacks += rel to reason },
        )

        val skillBytes = "---\nname: quick-check\n---\nFast workflow".toByteArray()
        val item = HotUpdateItem(
            name = "quick-check",
            kind = "skill",
            path = "skills/quick-check/SKILL.md",
            sha256 = Ed25519Verifier.sha256Hex(skillBytes),
        )
        fun signedManifest(releaseId: String, items: List<HotUpdateItem> = listOf(item), keyPair: com.wangzan101.mika.core.hotupdate.Ed25519Pure.KeyPairBytes = kp): String {
            val unsigned = HotUpdateManifest(1, releaseId, now, items, "")
            val sig = Ed25519Verifier.sign(unsigned.canonicalPayload(), keyPair.seed)
            return Json.encodeToString(unsigned.copy(signature = sig))
        }

        // 1. Forged signature (signed with attacker keypair) -> 100% rejected
        val attackerKp = Ed25519Verifier.generateKeyPair()
        val forged = assertThrows(HotUpdateRejected::class.java) {
            mgr.stage(signedManifest("v1.0.1-forged", keyPair = attackerKp), mapOf(item.path to skillBytes))
        }
        assertEquals("bad_signature", forged.code)

        // 2. Tampered payload (SHA-256 mismatch) -> 100% rejected
        val tampered = assertThrows(HotUpdateRejected::class.java) {
            mgr.stage(signedManifest("v1.0.1-tamper"), mapOf(item.path to "corrupted".toByteArray()))
        }
        assertEquals("sha256_mismatch", tampered.code)

        // 3. Unsigned .dex dynamic code attempt -> 100% rejected
        val dexBytes = byteArrayOf(0x64, 0x65, 0x78)
        val dexItem = HotUpdateItem("evil", "plugin", "plugins/evil.dex", Ed25519Verifier.sha256Hex(dexBytes))
        val dexRej = assertThrows(HotUpdateRejected::class.java) {
            mgr.stage(signedManifest("v1.0.1-dex", listOf(dexItem)), mapOf(dexItem.path to dexBytes))
        }
        assertEquals("unsafe_path", dexRej.code)

        // 4. Valid signed update: verify latency < 500ms, A/B slot transition, and crash-within-60s auto-rollback
        val t0 = System.nanoTime()
        val staged = mgr.stage(signedManifest("v1.0.2"), mapOf(item.path to skillBytes))
        val verifyMs = (System.nanoTime() - t0) / 1_000_000.0
        assertTrue("Ed25519 + SHA-256 verification took ${verifyMs}ms (limit 500ms)", verifyMs < 500.0)
        assertEquals(SlotPhase.PENDING_CONFIRM, staged.phase)
        assertEquals(Slot.A, staged.activeSlot)

        val trial = mgr.confirmAndActivate()
        assertEquals(Slot.B, trial.activeSlot)
        assertEquals(SlotPhase.TRIAL, trial.phase)

        // Simulate crash/restart 20s after activation (< 60s) -> auto rollback to Slot A!
        now += 20_000L
        val afterCrash = mgr.checkStartupHealth()
        assertEquals(Slot.A, afterCrash.activeSlot)
        assertEquals(SlotPhase.STABLE, afterCrash.phase)
        assertTrue("v1.0.2" in afterCrash.disabledReleases)
        assertEquals(listOf("v1.0.2" to "crash_within_60s"), rollbacks)

        // 5. Re-staging a previously disabled faulty release is blocked
        val blocked = assertThrows(HotUpdateRejected::class.java) {
            mgr.stage(signedManifest("v1.0.2"), mapOf(item.path to skillBytes))
        }
        assertEquals("release_disabled", blocked.code)

        // 6. Bad config rollback on 2 consecutive core task init failures
        mgr.stage(signedManifest("v1.0.3"), mapOf(item.path to skillBytes))
        mgr.confirmAndActivate()
        assertEquals(Slot.B, mgr.state().activeSlot)
        mgr.recordTaskInitOutcome(success = false)
        assertEquals(Slot.B, mgr.state().activeSlot) // 1 failure stays in trial
        val rolled2 = mgr.recordTaskInitOutcome(success = false)
        assertEquals(Slot.A, rolled2.activeSlot) // 2nd consecutive failure rolls back!
        assertEquals("v1.0.3" to "consecutive_init_failures", rollbacks.last())

        // 7. Bad config validation fails immediately -> instant rollback
        mgr.stage(signedManifest("v1.0.4-badcfg"), mapOf(item.path to skillBytes))
        val rolledCfg = mgr.confirmAndActivate(validateLoadedSlot = { false })
        assertEquals(Slot.A, rolledCfg.activeSlot)
        assertEquals("v1.0.4-badcfg" to "invalid_config", rollbacks.last())

        // 8. Healthy update promotes to STABLE after 60s
        mgr.stage(signedManifest("v1.0.5-good"), mapOf(item.path to skillBytes))
        mgr.confirmAndActivate()
        now += 65_000L
        val promoted = mgr.recordTaskInitOutcome(success = true)
        assertEquals(Slot.B, promoted.activeSlot)
        assertEquals(SlotPhase.STABLE, promoted.phase)
        assertNull(promoted.pendingReleaseId)
    }

    @Test fun compactPhoneElementsCapsBloatAndPrioritizesInteractiveControls() {
        val passive = (1..120).map { i ->
            UiElement("@e$i", "TextView", "计算机实习岗位详情说明文字第${i}条".repeat(3), 360, 100 + i * 10, listOf(0, 0, 720, 40), "com.hpbr.bosszhipin:id/tv_desc_$i", false, false, false)
        }
        val interactive = listOf(
            UiElement("@e201", "Button", "沟通", 600, 1450, listOf(500, 1400, 700, 1500), "com.hpbr.bosszhipin:id/btn_chat", true, false, false),
            UiElement("@e202", "Button", "实习", 220, 180, listOf(160, 140, 280, 220), "com.hpbr.bosszhipin:id/tab_intern", true, false, false),
        )
        val snap = ScreenSnapshot("p1", "com.hpbr.bosszhipin", passive + interactive, 720, 1600)
        val fullJson = com.wangzan101.mika.core.screen.uistate.ScreenJson.elements(snap, Int.MAX_VALUE).first.toString()
        val (compactArr, omitted) = com.wangzan101.mika.core.screen.uistate.ScreenJson.elementsCompact(snap)
        val compactJson = compactArr.toString()
        assertTrue("Expected full JSON > 10KB, was ${fullJson.length}", fullJson.length > 10_000)
        assertTrue("Compact elements exceeded 2400 chars: ${compactJson.length}", compactJson.length <= 2_400)
        assertTrue("Expected omitted > 0", omitted > 0)
        assertTrue("Interactive button 沟通 must be preserved", compactJson.contains("沟通"))
        assertTrue("Interactive button 实习 must be preserved", compactJson.contains("实习"))
    }

    @Test fun fastGlobalPacePreservesAntiRiskControlHumanDwellForCarefulApps() {
        val plan = com.wangzan101.mika.core.cap.phone.AppPacePlan(
            global = com.wangzan101.mika.core.cap.phone.OperatingPace.FAST,
            overrides = mapOf("com.hpbr.bosszhipin" to com.wangzan101.mika.core.cap.phone.OperatingPace.HUMAN),
        )
        val pacing = plan.appPacing(kotlin.random.Random(42))
        assertEquals(com.wangzan101.mika.core.cap.phone.OperatingPace.HUMAN, plan.of("com.hpbr.bosszhipin"))
        assertEquals(com.wangzan101.mika.core.cap.phone.OperatingPace.FAST, plan.of("com.android.settings"))
        repeat(20) { i ->
            pacing.noteAction("com.hpbr.bosszhipin", i * 10_000L, newScreen = true, tempo = com.wangzan101.mika.core.cap.phone.AppTempo.CAREFUL)
            val wait = pacing.waitBefore(i * 10_000L, textChars = 800)
            assertTrue("Expected safe human dwell in 2200..6500ms for careful app, got ${wait}ms", wait in 2_200L..6_500L)
            assertTrue("Expected idleScroll enabled for careful app reading dwell", pacing.idleAllowed())
        }
        // Non-careful apps remain completely unthrottled under FAST global pace
        pacing.noteAction("com.android.settings", 300_000L, newScreen = true, tempo = com.wangzan101.mika.core.cap.phone.AppTempo.FAST)
        assertEquals(0L, pacing.waitBefore(300_000L, textChars = 800))
    }

    @Test fun stepSummaryAndCompressorPreserveWorkingMemoryAndThinkingAcrossFolds() {
        val compressor = ContextCompressor(
            tools = TOOLS,
            keepRecent = 2,
            structured = true,
            foldEvery = 1,
            slidingWindowImages = 1,
            screenPruneWindow = 2,
        )
        val history = mutableListOf<Message>()
        history += Message(Role.User, listOf(Part.Text("点完所有计算机岗位")), Author.User)
        val jobs = listOf("Java后端实习", "C++研发实习", "嵌入式软件工程师", "前端开发实习", "AI算法实习")
        jobs.forEachIndexed { idx, job ->
            val cid = "c-${idx + 1}"
            history += Message(
                Role.Assistant,
                listOf(
                    Part.Thinking("已处理第${idx + 1}个岗位：$job，下一步返回列表"),
                    Part.ToolCall(cid, "phone_tap", """{"ref":"@e${idx + 1}"}"""),
                ),
                Author.Mika,
            )
            history += Message(Role.Tool, listOf(Part.ToolResult(cid, """{"ok":true,"currentApp":"com.hpbr.bosszhipin"}""", isError = false)), Author.Mika)
        }
        val compressed = compressor.compress(history, contextTokens = 128_000)
        val allText = compressed.messages.flatMap { it.parts }.filterIsInstance<Part.Text>().joinToString("\n") { it.text }
        assertTrue("Folded summary should include Working memory section:\n$allText", allText.contains("Working memory"))
        assertTrue("Folded summary lost earlier processed job Java后端实习:\n$allText", allText.contains("Java后端实习"))
        assertTrue("Folded summary lost earlier processed job C++研发实习:\n$allText", allText.contains("C++研发实习"))
    }

    @Test fun prefixStableCachingPreservesExactPrefixBetweenCompactions() {
        val compressor = ContextCompressor(
            tools = TOOLS,
            keepRecent = ContextCompressor.LEAN_KEEP_RECENT,
            structured = true,
            diffScreens = true,
            triggerOverride = ContextCompressor.LEAN_TRIGGER_TOKENS,
            foldEvery = ContextCompressor.LEAN_FOLD_EVERY,
            slidingWindowImages = ContextCompressor.DEFAULT_SLIDING_WINDOW_IMAGES,
            screenPruneWindow = ContextCompressor.LEAN_SCREEN_PRUNE_WINDOW,
        )
        val history = mutableListOf(Message(Role.User, listOf(Part.Text("持续处理列表任务")), Author.User))
        var prevSent: List<Message>? = null
        var exactPrefixHits = 0
        for (step in 1..6) {
            val cid = "p$step"
            history += Message(Role.Assistant, listOf(Part.ToolCall(cid, "phone_tap", """{"ref":"@e$step"}""")), Author.Mika)
            history += Message(Role.Tool, listOf(Part.ToolResult(cid, """{"ok":true,"screen":{"snapshotId":"s$step","elements":[]}}""", isError = false)), Author.Mika)
            val out = compressor.compress(history, contextTokens = 128_000)
            if (prevSent != null && out.messages.size >= prevSent.size && out.messages.subList(0, prevSent.size) == prevSent) {
                exactPrefixHits++
            }
            prevSent = out.messages
        }
        // Steps 2..6 must all be 100% prefix-identical to the prior step (zero prefix busting -> high KV cache hit rate)
        assertEquals(5, exactPrefixHits)
    }

    @Test fun explicitContinuationSkipsDiscussMisclassificationAndSuffixedLeakedCallIsCaught() = runTest {
        val fakeJudge = FakeModel(com.wangzan101.mika.core.testing.answerReply("DISCUSS"))
        assertEquals(IntentGate.Intent.Act, IntentGate(fakeJudge).assess("继续沟通", emptyList()))
        assertEquals(IntentGate.Intent.Act, IntentGate(fakeJudge).assess("从断点继续：继续沟通", emptyList()))
        assertEquals(IntentGate.Intent.Act, IntentGate(fakeJudge).assess("继续做", emptyList()))
        assertTrue("Continuation must skip LLM Discuss trap", fakeJudge.requests.isEmpty())

        val leaked = "我接着执行。<tool_calls:6124c78e><tool_call:6124c78e>phone_list_apps</tool_call:6124c78e></tool_calls:6124c78e>"
        assertEquals("phone_list_apps", LeakedToolCall.find(leaked, listOf("phone_list_apps", "phone_tap")))
    }

    @Test fun promptTokenOptimizerSortsDeterministicallyAndCutsToolSchemaOverhead() {
        val longDesc = "Tap a UI element on the virtual screen by reference or coordinates.\n\n" +
            "Detailed explanation: ".repeat(18) + "Always inspect screen state after tapping."
        val verboseSchema = """{
            "type": "object",
            "title": "TapArgs",
            "properties": {
                "x": {"type": "integer", "description": "Horizontal coordinate in normalized 0..999 screen space with lots of redundant documentation text here"},
                "ref": {"type": "string", "description": "Stable element reference id like @e12 returned in the latest observe snapshot with extra prose"},
                "mode": {"type": "string", "enum": ["tap", "double"], "examples": ["tap"]}
            },
            "required": ["ref"]
        }"""
        val raw = listOf(
            com.wangzan101.mika.core.model.ToolSpec("phone_tap", longDesc, verboseSchema),
            com.wangzan101.mika.core.model.ToolSpec("phone_back", longDesc, verboseSchema),
        )
        val compact = PromptTokenOptimizer.compactToolSpecs(raw)
        // Sorted deterministically by name
        assertEquals(listOf("phone_back", "phone_tap"), compact.map { it.name })
        // Significant size reduction while keeping schema keys & enum intact
        val rawSize = raw.sumOf { it.description.length + it.parametersJsonSchema.length }
        val compactSize = compact.sumOf { it.description.length + it.parametersJsonSchema.length }
        assertTrue("Expected >= 45% tool schema reduction, raw=$rawSize compact=$compactSize", compactSize < rawSize * 0.55)
        assertTrue(compact[0].parametersJsonSchema.contains("\"required\":[\"ref\"]"))
        assertTrue(compact[0].parametersJsonSchema.contains("\"enum\":[\"tap\",\"double\"]"))
        assertFalse(compact[0].parametersJsonSchema.contains("\"examples\""))
        // Byte-identical across repeated calls
        assertEquals(compact, PromptTokenOptimizer.compactToolSpecs(raw.reversed()))
    }

    @Test fun midTaskUnexpectedLogoutTriggersTakeoverHintInsteadOfAutoReloginLoop() {
        val dummyPort = object : com.wangzan101.mika.core.screen.uistate.ScreenPort {
            override suspend fun snapshot() = ScreenSnapshot("p1", "com.hpbr.bosszhipin", emptyList(), 720, 1600)
            override suspend fun screenshotPng(): ByteArray? = null
            override suspend fun tapRef(ref: String, snapshotId: String) = com.wangzan101.mika.core.screen.uistate.ActionResult.Ok()
            override suspend fun tapXY(x: Int, y: Int) = com.wangzan101.mika.core.screen.uistate.ActionResult.Ok()
            override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = com.wangzan101.mika.core.screen.uistate.ActionResult.Ok()
            override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean) = com.wangzan101.mika.core.screen.uistate.ActionResult.Ok()
            override suspend fun typeText(ref: String?, snapshotId: String?, text: String) = com.wangzan101.mika.core.screen.uistate.ActionResult.Ok()
            override suspend fun clearText(ref: String?, snapshotId: String?) = com.wangzan101.mika.core.screen.uistate.ActionResult.Ok()
            override suspend fun back() = com.wangzan101.mika.core.screen.uistate.ActionResult.Ok()
            override suspend fun pressKey(keyCode: Int) = com.wangzan101.mika.core.screen.uistate.ActionResult.Ok()
            override suspend fun openApp(packageName: String, cold: Boolean) = com.wangzan101.mika.core.screen.uistate.ActionResult.Ok()
            override suspend fun listApps() = emptyList<Pair<String, String>>()
            override suspend fun waitStable(timeoutMs: Long) = true
        }
        val session = com.wangzan101.mika.core.screen.uistate.ScreenSession(
            surface = com.wangzan101.mika.core.screen.uistate.Surface(
                com.wangzan101.mika.core.cap.phone.PHONE_FAMILY,
                dummyPort,
                declaredTarget = { it },
                targetNote = "package",
            ),
            stableRefs = false,
            visionEnabled = false,
            recordFrames = false,
            lastRead = { null },
            shots = com.wangzan101.mika.core.screen.visual.Shots(),
        )
        fun snap(vararg labels: String) = ScreenSnapshot(
            snapshotId = "p1",
            packageName = "com.hpbr.bosszhipin",
            elements = labels.mapIndexed { i, label ->
                UiElement("@e$i", "Button", label, 150, i * 20 + 9, listOf(0, i * 20, 300, i * 20 + 18), null, true, false, false)
            },
            width = 720,
            height = 1600,
        )
        // Before ever seeing a logged-in screen, normal login wall does not claim "mid-task logout"
        assertEquals(null, session.sessionKickHint(snap("BOSS直聘", "微信登录", "本机号码一键登录"), null))
        // Observe logged-in job list screen
        assertEquals(null, session.sessionKickHint(snap("推荐", "附近", "最新", "后端开发实习", "立即沟通", "职位", "消息"), null))
        // Mid-task kick back to login wall MUST emit takeover hint forbidding relogin loop
        val kickHint = session.sessionKickHint(snap("BOSS直聘", "微信登录", "本机号码一键登录"), null)
        assertTrue("Expected unexpected mid-task logout takeover hint, got $kickHint", kickHint != null && kickHint.contains("hand_to_user(reason=\"login\")"))
        // Explicit risk-control prompt ALWAYS emits captcha takeover hint
        val riskHint = session.sessionKickHint(snap("提示", "您的环境存在异常，请稍后再试"), null)
        assertTrue("Expected risk-control takeover hint, got $riskHint", riskHint != null && riskHint.contains("hand_to_user(reason=\"captcha\")"))
    }
}
