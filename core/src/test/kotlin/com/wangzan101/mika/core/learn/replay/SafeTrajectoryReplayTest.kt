package com.wangzan101.mika.core.learn.replay

import com.wangzan101.mika.core.agent.AgentLoop
import com.wangzan101.mika.core.agent.FakeModel
import com.wangzan101.mika.core.agent.StepMetricsRecorder
import com.wangzan101.mika.core.agent.UiSettledWaiter
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement
import com.wangzan101.mika.core.testing.answerReply
import com.wangzan101.mika.core.tool.FakeScreen
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeTrajectoryReplayTest {

    private fun rawStep(
        index: Int,
        tool: String,
        resId: String? = null,
        text: String? = null,
        beforePkg: String = "com.android.settings",
        afterPkg: String = "com.android.settings",
        beforeTexts: List<String> = listOf("Settings", "Display"),
        afterTexts: List<String> = listOf("Display", "Brightness"),
        argsJson: String = "{}",
        effective: Boolean = true,
        unique: Boolean = true,
        outward: Boolean = false,
    ) = SafeTrajectoryDistiller.RawRecordedStep(
        stepIndex = index,
        tool = tool,
        action = tool.removePrefix("phone_"),
        resourceId = resId,
        text = text,
        contentDesc = null,
        beforePackage = beforePkg,
        afterPackage = afterPkg,
        beforeTexts = beforeTexts,
        afterTexts = afterTexts,
        argsJson = argsJson,
        effective = effective,
        uniqueAtRecord = unique,
        protectedScreen = false,
        outward = outward,
    )

    @Test
    fun distillationRemovesNoiseFailedRetriesAndBacktracks() {
        val raw = listOf(
            rawStep(1, "phone_observe", effective = true),
            rawStep(2, "phone_launch_app", argsJson = """{"package":"com.android.settings"}"""),
            // Failed tap attempt
            rawStep(3, "phone_tap", resId = "com.android.settings:id/missing", text = "Wrong", effective = false),
            // Dead-end tap + back returning to same page
            rawStep(4, "phone_tap", resId = "com.android.settings:id/sound", text = "Sound", beforeTexts = listOf("Settings", "Display"), afterTexts = listOf("Sound", "Volume")),
            rawStep(5, "phone_back", beforeTexts = listOf("Sound", "Volume"), afterTexts = listOf("Settings", "Display")),
            // Valid static navigation tap
            rawStep(6, "phone_tap", resId = "com.android.settings:id/display", text = "Display"),
            // Duplicate retry on same target
            rawStep(7, "phone_tap", resId = "com.android.settings:id/display", text = "Display"),
        )

        val traj = SafeTrajectoryDistiller.distillFromRawSteps("打开系统设置进入显示设置", raw, nowMs = 1000L)
        assertNotNull(traj)
        assertEquals(ReplayPolicy.SAFE_STATIC.wire, traj!!.replayPolicy)
        assertEquals("com.android.settings", traj.entryPackage)
        val steps = traj.steps()
        assertEquals(1, steps.size)
        assertEquals("com.android.settings:id/display", steps[0].resourceId)
        assertEquals("Display", steps[0].text)
    }

    @Test
    fun staticTrajectoryReplaysWithZeroLlmAndRecordsMetrics() = runBlocking {
        val store = InMemoryDistilledTrajectoryStore()
        val raw = listOf(
            rawStep(1, "phone_launch_app", argsJson = """{"package":"com.android.settings"}"""),
            rawStep(2, "phone_tap", resId = "com.android.settings:id/display", text = "Display"),
        )
        val traj = SafeTrajectoryDistiller.distillFromRawSteps("打开系统设置进入显示设置", raw, nowMs = 1000L)!!
        store.upsert(traj)

        val tapped = mutableListOf<String>()
        var launchedPkg: String? = null
        val port = object : SafeTrajectoryReplayer.ReplayPort {
            override suspend fun openIntent(action: String?, uri: String?, packageName: String?) = true
            override suspend fun launchPackage(packageName: String): Boolean {
                launchedPkg = packageName
                return true
            }
            override suspend fun snapshot(): ScreenSnapshot = ScreenSnapshot(
                snapshotId = "snap-1",
                packageName = "com.android.settings",
                width = 1080,
                height = 2400,
                elements = listOf(
                    UiElement(
                        ref = "e1",
                        role = "button",
                        name = "Display",
                        centerX = 500,
                        centerY = 400,
                        bounds = listOf(0, 350, 1000, 450),
                        clickable = true,
                        editable = false,
                        scrollable = false,
                        resourceId = "com.android.settings:id/display",
                    ),
                    UiElement(
                        ref = "e2",
                        role = "button",
                        name = "Sound",
                        centerX = 500,
                        centerY = 500,
                        bounds = listOf(0, 450, 1000, 550),
                        clickable = true,
                        editable = false,
                        scrollable = false,
                        resourceId = "com.android.settings:id/sound",
                    ),
                ),
            )
            override suspend fun tapElement(ref: String, snapshotId: String): Boolean {
                tapped += "$ref@$snapshotId"
                return true
            }
            override suspend fun back() = true
        }

        val metrics = StepMetricsRecorder(clock = { 2000L })
        val waiter = UiSettledWaiter(pollMs = 1L, stableMs = 1L, timeoutMs = 20L)
        val outcome = SafeTrajectoryReplayer.replay(
            goal = "打开系统设置进入显示设置",
            store = store,
            port = port,
            settledWaiter = waiter,
            isSettled = { true },
            metrics = metrics,
            clock = { 2000L },
        )

        assertTrue(outcome is SafeTrajectoryReplayer.Outcome.Completed)
        val completed = outcome as SafeTrajectoryReplayer.Outcome.Completed
        assertEquals(2, completed.executedSteps) // entry launch + 1 static tap
        assertEquals("com.android.settings", launchedPkg)
        assertEquals(listOf("e1@snap-1"), tapped)
        assertEquals(listOf("phone_launch_app", "phone_tap"), completed.handoff.executed.map { it.action })
        assertEquals("com.android.settings:id/display", completed.handoff.executed.last().target)
        assertEquals("com.android.settings", completed.handoff.observedPackage)

        val summary = metrics.summary("打开系统设置进入显示设置")
        assertTrue(summary.contains("\"replay_steps\":2"))
        assertTrue(summary.contains("\"llm_steps\":0"))
        assertEquals(2, store.listAll().first().successCount)
    }

    @Test
    fun anchorMismatchAbortsSafelyIncrementsFailCountAndHandsBackToLlm() = runBlocking {
        val store = InMemoryDistilledTrajectoryStore()
        val traj = DistilledTrajectory(
            id = "traj-mismatch",
            normalizedIntent = SafeTrajectoryDistiller.normalizeIntent("打开系统设置进入关于手机"),
            entryPackage = "com.android.settings",
            stepsJson = DistilledTrajectory.encodeSteps(
                listOf(
                    DistilledStep(
                        tool = "phone_tap",
                        action = "tap",
                        resourceId = "com.android.settings:id/about_phone",
                        text = "About phone",
                        expectedPackage = "com.android.settings",
                    ),
                ),
            ),
            replayPolicy = ReplayPolicy.SAFE_STATIC.wire,
        )
        store.upsert(traj)

        var tapAttempted = false
        val driftedPort = object : SafeTrajectoryReplayer.ReplayPort {
            override suspend fun openIntent(action: String?, uri: String?, packageName: String?) = true
            override suspend fun launchPackage(packageName: String) = true
            override suspend fun snapshot(): ScreenSnapshot = ScreenSnapshot(
                snapshotId = "snap-drift",
                packageName = "com.android.settings",
                width = 1080,
                height = 2400,
                elements = listOf(
                    UiElement(
                        ref = "e9",
                        role = "button",
                        name = "Completely Different Menu",
                        centerX = 500,
                        centerY = 400,
                        bounds = listOf(0, 350, 1000, 450),
                        clickable = true,
                        editable = false,
                        scrollable = false,
                        resourceId = "com.android.settings:id/other",
                    ),
                ),
            )
            override suspend fun tapElement(ref: String, snapshotId: String): Boolean {
                tapAttempted = true
                return true
            }
            override suspend fun back() = true
        }

        val outcome = SafeTrajectoryReplayer.replay(
            goal = "打开系统设置进入关于手机",
            store = store,
            port = driftedPort,
        )

        assertTrue(outcome is SafeTrajectoryReplayer.Outcome.Diverged)
        assertTrue("Must never tap when anchor mismatches", !tapAttempted)
        val diverged = outcome as SafeTrajectoryReplayer.Outcome.Diverged
        assertTrue(diverged.reason.contains("anchor_mismatch"))
        assertEquals(1, store.listAll().first().failCount)
    }

    @Test
    fun firstLlmRequestReceivesCompletedOrInterruptedNavigationWithoutRetriedActions() = runBlocking {
        val goal = "进入设备信息页"
        val pkg = "com.android.settings"
        val resource = "$pkg:id/device_info"
        val trajectory = DistilledTrajectory(
            id = "settings-route", normalizedIntent = SafeTrajectoryDistiller.normalizeIntent(goal), entryPackage = pkg,
            stepsJson = DistilledTrajectory.encodeSteps(listOf(
                DistilledStep("phone_tap", "tap", resource, "Device info", expectedPackage = pkg),
            )),
        )
        for (anchorMatches in listOf(true, false)) {
            val actions = mutableListOf<String>()
            val store = InMemoryDistilledTrajectoryStore().apply { upsert(trajectory) }
            val port = object : SafeTrajectoryReplayer.ReplayPort {
                override suspend fun openIntent(action: String?, uri: String?, packageName: String?) = error("unexpected intent")
                override suspend fun launchPackage(packageName: String): Boolean { actions += "launch"; return true }
                override suspend fun tapElement(ref: String, snapshotId: String): Boolean { actions += "tap"; return true }
                override suspend fun back() = error("unexpected back")
                override suspend fun snapshot(): ScreenSnapshot {
                    val label = when {
                        "tap" in actions -> "Device information"
                        anchorMatches -> "Device info"
                        else -> "System settings"
                    }
                    val id = if (anchorMatches && "tap" !in actions) resource else null
                    return ScreenSnapshot("device", pkg, listOf(UiElement(
                        "@e1", "Button", label, 100, 100, listOf(0, 0, 200, 200), id,
                        clickable = true, editable = false, scrollable = false,
                    )), 720, 1600)
                }
            }
            val model = FakeModel(answerReply("已读取当前页面。"))
            AgentLoop(model, toolDispatcher(FakeScreen()), "BASE", distilledTrajectoryStore = store, safeReplayPort = port).run(goal)
            val prompt = model.requests.first().flatMap { it.parts }.filterIsInstance<Part.Text>().joinToString("\n") { it.text }
            assertTrue(prompt, prompt.contains("replay_navigation_handoff"))
            assertTrue(prompt, prompt.contains("\"action\":\"phone_launch_app\""))
            if (anchorMatches) {
                assertEquals(listOf("launch", "tap"), actions)
                assertTrue(prompt, prompt.contains("\"status\":\"navigation_completed\""))
                assertTrue(prompt, prompt.contains("\"target\":\"$resource\""))
                assertTrue(prompt, prompt.contains("Device information"))
            } else {
                assertEquals(listOf("launch"), actions)
                assertTrue(prompt, prompt.contains("\"status\":\"navigation_interrupted\""))
                assertTrue(prompt, prompt.contains("\"next_unfinished_step\":2"))
                assertTrue(prompt, prompt.contains("System settings"))
            }
        }
    }

    @Test
    fun highRiskOutboundAndDynamicActionsAreNeverReplayed() = runBlocking {
        // 1. Sequence with static navigation prefix followed by outbound send/payment action -> only static prefix retained
        val mixedRaw = listOf(
            rawStep(1, "phone_launch_app", argsJson = """{"package":"com.example.shop"}""", beforePkg = "com.example.shop", afterPkg = "com.example.shop"),
            rawStep(2, "phone_tap", resId = "com.example.shop:id/tab_orders", text = "Orders", beforePkg = "com.example.shop", afterPkg = "com.example.shop"),
            rawStep(3, "phone_tap", resId = "com.example.shop:id/btn_pay", text = "确认支付", beforePkg = "com.example.shop", afterPkg = "com.example.shop", outward = true),
        )
        val truncated = SafeTrajectoryDistiller.distillFromRawSteps("查看订单并支付", mixedRaw, nowMs = 1000L)!!
        assertEquals(ReplayPolicy.SAFE_STATIC.wire, truncated.replayPolicy)
        assertEquals(1, truncated.steps().size)
        assertEquals("Orders", truncated.steps()[0].text)

        // 2. Dynamic feed item click without safe entry -> non_replayable
        val dynamicOnly = listOf(
            rawStep(1, "phone_tap", resId = "com.example.feed:id/recycler_item_root", text = "Dynamic feed item #42", unique = false),
        )
        val nonReplayable = SafeTrajectoryDistiller.distillFromRawSteps("点第一条动态", dynamicOnly, nowMs = 1000L)!!
        assertEquals(ReplayPolicy.NON_REPLAYABLE.wire, nonReplayable.replayPolicy)
        assertTrue(nonReplayable.steps().isEmpty())

        // 3. Replayer strictly refuses non_replayable or tampered unsafe trajectory
        val store = InMemoryDistilledTrajectoryStore()
        store.upsert(nonReplayable)
        val port = object : SafeTrajectoryReplayer.ReplayPort {
            override suspend fun openIntent(action: String?, uri: String?, packageName: String?) = error("must not run")
            override suspend fun launchPackage(packageName: String) = error("must not run")
            override suspend fun snapshot(): ScreenSnapshot? = error("must not run")
            override suspend fun tapElement(ref: String, snapshotId: String) = error("must not run")
            override suspend fun back() = error("must not run")
        }
        val outcome = SafeTrajectoryReplayer.replay("点第一条动态", store, port)
        assertTrue(outcome is SafeTrajectoryReplayer.Outcome.NotMatched)

        // Even if a store returns a tampered unsafe step under safe_static policy, Replayer refuses it
        val tamperedStore = object : DistilledTrajectoryStore by store {
            override fun findBestMatch(normalizedIntent: String): DistilledTrajectory = DistilledTrajectory(
                id = "tampered",
                normalizedIntent = normalizedIntent,
                entryPackage = "com.example.bank",
                stepsJson = DistilledTrajectory.encodeSteps(
                    listOf(DistilledStep("phone_tap", "tap", "com.example.bank:id/transfer", "确认转账", expectedPackage = "com.example.bank")),
                ),
                replayPolicy = ReplayPolicy.SAFE_STATIC.wire,
            )
        }
        val refused = SafeTrajectoryReplayer.replay("转账测试", tamperedStore, port)
        assertTrue(refused is SafeTrajectoryReplayer.Outcome.RefusedUnsafe)
    }
}
