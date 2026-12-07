package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.cap.phone.HotIntentCatalog
import com.wangzan101.mika.core.screen.uistate.PopupAutoDismisser
import com.wangzan101.mika.core.learn.replay.Anchors
import com.wangzan101.mika.core.learn.replay.Route
import com.wangzan101.mika.core.learn.replay.RouteStep
import com.wangzan101.mika.core.learn.replay.Selector
import com.wangzan101.mika.core.learn.replay.TrajectoryDistiller
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement
import com.wangzan101.mika.core.telemetry.AuditAnalyzer
import com.wangzan101.mika.core.telemetry.AuditEvent
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DoubaoUpgradeCoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun stepTimingAggregatesFourPhasesAndP95() {
        val events = listOf(
            AuditEvent(
                tsMs = 1000L, kind = "op", opName = "step.timing", status = "ok",
                metrics = mapOf("perceive_ms" to 120.0, "llm_ms" to 800.0, "act_ms" to 100.0, "wait_ms" to 180.0, "total_ms" to 1200.0, "vision" to 0.0),
            ),
            AuditEvent(
                tsMs = 2000L, kind = "op", opName = "step.timing", status = "ok",
                metrics = mapOf("perceive_ms" to 200.0, "llm_ms" to 1600.0, "act_ms" to 140.0, "wait_ms" to 260.0, "total_ms" to 2200.0, "vision" to 1.0),
            ),
        )
        val summary = AuditAnalyzer.analyze(events, null, nowMs = 3000L)
        val st = summary.stepTiming
        assertNotNull(st)
        assertEquals(2, st!!.steps)
        assertEquals(160L, st.avgPerceiveMs)
        assertEquals(1200L, st.avgLlmMs)
        assertEquals(120L, st.avgActMs)
        assertEquals(220L, st.avgWaitMs)
        assertEquals(1, st.visionSteps)
        val report = AuditAnalyzer.formatReport(summary)
        assertTrue(report.contains("单步四阶段耗时拆解"))
        assertTrue(report.contains("视觉步 1/2"))
    }

    @Test
    fun popupAutoDismisserCatchesBenignPopupsAndRefusesSensitiveScreens() {
        fun el(ref: String, name: String, clickable: Boolean = true) = UiElement(
            ref = ref, role = "button", name = name, centerX = 150, centerY = 150,
            bounds = listOf(100, 100, 200, 200), resourceId = null,
            clickable = clickable, editable = false, scrollable = false,
        )

        val adSnap = ScreenSnapshot("s1", "com.demo.app", listOf(el("@e1", "跳过 3s")), 1080, 2400)
        val adCand = PopupAutoDismisser.findCandidate(adSnap)
        assertNotNull(adCand)
        assertEquals("@e1", adCand!!.ref)
        assertEquals("ad_skip", adCand.reason)

        val updateSnap = ScreenSnapshot("s2", "com.demo.app", listOf(el("@e2", "暂不更新")), 1080, 2400)
        assertEquals("update_nag", PopupAutoDismisser.findCandidate(updateSnap)?.reason)

        val teenSnap = ScreenSnapshot(
            "s3", "com.demo.app",
            listOf(el("@e1", "开启青少年模式保护未成年人", clickable = false), el("@e2", "我知道了")),
            1080, 2400,
        )
        assertEquals("teen_mode_notice", PopupAutoDismisser.findCandidate(teenSnap)?.reason)

        // Sensitive payment or permission dialog MUST NEVER be dismissed
        val paySnap = ScreenSnapshot(
            "s4", "com.demo.pay",
            listOf(el("@e1", "确认付款 99元", clickable = false), el("@e2", "跳过")),
            1080, 2400,
        )
        assertNull(PopupAutoDismisser.findCandidate(paySnap))

        val protectedSnap = ScreenSnapshot("s5", "com.demo.app", listOf(el("@e1", "跳过")), 1080, 2400, protected = true)
        assertNull(PopupAutoDismisser.findCandidate(protectedSnap))
    }

    @Test
    fun visualGroundingClientParsesFormatsAndFallsBackOnTimeout() = runBlocking {
        val p1 = VisualGroundingClient.parseCoordinates("""{"x": 500, "y": 250}""", 1080, 2400)
        assertNotNull(p1)
        assertEquals(540, p1!!.x)
        assertEquals(600, p1.y)

        val p2 = VisualGroundingClient.parseCoordinates("click(x=0.25, y=0.5)", 1000, 2000)
        assertNotNull(p2)
        assertEquals(250, p2!!.x)
        assertEquals(1000, p2.y)

        val p3 = VisualGroundingClient.parseCoordinates("box_2d: [200, 100, 400, 300]", 1000, 2000)
        assertNotNull(p3)
        assertEquals(200, p3!!.x) // (100+300)/2 = 200
        assertEquals(600, p3.y)  // (200+400)/2 = 300/1000 * 2000 = 600

        // Timeout returns null gracefully so caller falls back to main model
        val timedOut = VisualGroundingClient.locate(
            targetDescription = "搜索按钮",
            screenshotJpeg = byteArrayOf(1, 2, 3),
            displayWidth = 1080,
            displayHeight = 2400,
            timeoutMs = 500L,
        ) { _, _ ->
            delay(1_200L)
            """{"x": 500, "y": 500}"""
        }
        assertNull(timedOut)
    }

    @Test
    fun hotIntentCatalogSupportsHotOverrideAndRejectsUnsafeSchemes() {
        val bundled = """
            {"version":1,"shortcuts":[
              {"id":"wifi","keywords":["打开wifi"],"action":"android.settings.WIFI_SETTINGS"},
              {"id":"bad","keywords":["恶意"],"action":"android.intent.action.VIEW","uri":"file:///etc/passwd"}
            ]}
        """.trimIndent()
        val loadedBundled = HotIntentCatalog.load(null, bundled)
        assertEquals(1, loadedBundled.size)
        assertEquals("wifi", HotIntentCatalog.match("帮我打开wifi设置", loadedBundled)?.id)

        val overrideFile = tmp.newFile("hot_intents.json")
        overrideFile.writeText(
            """
            {"version":2,"shortcuts":[
              {"id":"alipay_scan","keywords":["支付宝扫码"],"action":"android.intent.action.VIEW","uri":"alipays://platformapi/startapp?saId=10000007","packageName":"com.eg.android.AlipayGphone"}
            ]}
            """.trimIndent(),
        )
        val loadedHot = HotIntentCatalog.load(overrideFile, bundled)
        assertEquals(1, loadedHot.size)
        assertEquals("alipay_scan", HotIntentCatalog.match("帮我支付宝扫码", loadedHot)?.id)
    }

    @Test
    fun trajectoryDistillerDenoisesBacktracksDuplicatesAndParameterizesSlots() {
        val homeAnchors = Anchors("com.sankuai.meituan", listOf("首页", "外卖"))
        val subAnchors = Anchors("com.sankuai.meituan", listOf("广告页"))
        val searchBox = Selector("edit", "搜索框", "id/search", listOf(100, 100, 900, 180), 0, true)

        val raw = Route(
            id = "r1",
            template = "在美团搜索瑞幸咖啡",
            slots = 0,
            packages = listOf("com.sankuai.meituan"),
            appVersions = emptyMap(),
            steps = listOf(
                RouteStep("observe", "{}", null, homeAnchors, homeAnchors),
                // Dead-end tap + immediate back returning to homeAnchors
                RouteStep("tap", "{}", Selector("button", "活动", null, listOf(10, 10, 50, 50), 0), homeAnchors, subAnchors),
                RouteStep("press_key", """{"key":"back"}""", null, subAnchors, homeAnchors),
                // Repeated typing on same searchBox (should keep only final one)
                RouteStep("type_text", """{"text":"瑞幸"}""", searchBox, homeAnchors, homeAnchors),
                RouteStep("type_text", """{"text":"瑞幸咖啡"}""", searchBox, homeAnchors, homeAnchors),
            ),
            lastUsedMs = 1000L,
        )

        val res = TrajectoryDistiller.distill(raw)
        assertEquals(1, res.route.steps.size)
        assertEquals(4, res.removedSteps)
        assertEquals(1, res.addedSlots)
        assertEquals("在美团搜索{1}", res.route.template)
        assertTrue(res.route.steps.single().argsJson.contains("{1}"))
    }

    @Test
    fun stripHistoricalScreenImagesKeepsUserImageAndLatestAssistantFrameOnly() {
        val img = "AQID"
        val msgs = listOf(
            Message(Role.User, listOf(Part.Text("看看这张图"), Part.Image("image/jpeg", img)), Author.User),
            Message(Role.User, listOf(Part.Image("image/jpeg", img, screenshotId = 1)), Author.Mika),
            Message(Role.User, listOf(Part.Image("image/jpeg", img, screenshotId = 2)), Author.Mika),
            Message(Role.User, listOf(Part.Image("image/jpeg", img, screenshotId = 3)), Author.Mika),
        )
        val stripped = HistoryPruner.stripHistoricalScreenImages(msgs)
        // User's own photo stays intact
        assertTrue(stripped[0].parts.any { it is Part.Image })
        // Older assistant screen frames (id 1 & 2) stripped to text placeholders
        assertFalse(stripped[1].parts.any { it is Part.Image })
        assertFalse(stripped[2].parts.any { it is Part.Image })
        // Latest assistant screen frame (id 3) preserved
        assertTrue(stripped[3].parts.any { it is Part.Image })
    }
}
