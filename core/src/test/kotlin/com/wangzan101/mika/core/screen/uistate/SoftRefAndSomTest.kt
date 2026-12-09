package com.wangzan101.mika.core.screen.uistate

import com.wangzan101.mika.core.agent.GoalChecklist
import com.wangzan101.mika.core.agent.TaskProgressTracker
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.screen.vision.IconBox
import com.wangzan101.mika.core.screen.vision.SomAnnotator
import com.wangzan101.mika.core.screen.vision.SomBox
import com.wangzan101.mika.core.screen.vision.SomSource
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.tool.execute
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class DynamicTapScreen(
    private val shots: List<ScreenSnapshot>,
) : ScreenPort by FakeScreen() {
    var index = 0
    val tapRefCalls = mutableListOf<String>()
    val tapXYCalls = mutableListOf<Pair<Int, Int>>()
    var ocrLines: List<VisibleTextLine> = emptyList()
    var detectedIcons: List<IconBox> = emptyList()
    var failPortRefOnce = false
    var somAnnotated = false

    override suspend fun snapshot(): ScreenSnapshot {
        val snap = shots[index.coerceAtMost(shots.lastIndex)]
        index++
        return snap
    }

    override suspend fun peek(): ScreenSnapshot = shots[(index - 1).coerceIn(0, shots.lastIndex)]

    override suspend fun readVisibleText(): List<VisibleTextLine>? = ocrLines

    override suspend fun detectIconBoxes(png: ByteArray?): List<IconBox> = detectedIcons

    override suspend fun screenshotPng(): ByteArray = byteArrayOf(1, 2, 3, 4)

    override suspend fun annotateSomImage(png: ByteArray, boxes: List<SomBox>): ByteArray {
        somAnnotated = boxes.isNotEmpty()
        return png + byteArrayOf(9)
    }

    override suspend fun tapRef(ref: String, snapshotId: String): ActionResult {
        if (failPortRefOnce) {
            failPortRefOnce = false
            return ActionResult.Failed("ref_expired")
        }
        tapRefCalls += "$ref@$snapshotId"
        return ActionResult.Ok(changed = true)
    }

    override suspend fun tapXY(x: Int, y: Int): ActionResult {
        tapXYCalls += x to y
        return ActionResult.Ok(changed = true)
    }
}

class SoftRefAndSomTest {
    private fun el(ref: String, name: String, x: Int, y: Int, rid: String? = null, role: String = "button") = UiElement(
        ref = ref,
        role = role,
        name = name,
        centerX = x,
        centerY = y,
        bounds = listOf((x - 40).coerceIn(0, 999), (y - 30).coerceIn(0, 999), (x + 40).coerceIn(0, 999), (y + 30).coerceIn(0, 999)),
        resourceId = rid,
        clickable = true,
        editable = false,
        scrollable = false,
    )

    @Test fun checklistTracksIncrementalAndCompactConfirmations() {
        val events = mutableListOf<RunEvent>()
        val tracker = TaskProgressTracker({ 100L }, events::add)
        tracker.accept("""<task_progress>{"criteria":["打开软件","领取奖励","确认到账"]}</task_progress>""", 1)
        assertEquals(GoalChecklist(listOf("打开软件", "领取奖励", "确认到账"), emptySet(), false), tracker.state(1)?.goals)

        tracker.accept("""<task_progress>{"confirmed":[{"id":1,"evidence":"已打开首页"}]}</task_progress>""", 2)
        assertEquals(setOf(1), tracker.state(2)?.goals?.confirmed)
        assertTrue(tracker.pending(3)?.contains("<task_progress>") == true)

        tracker.accept("""<task_progress>{"confirmed":[2]}</task_progress>""", 3)
        assertEquals(setOf(1, 2), tracker.state(3)?.goals?.confirmed)

        tracker.accept("""<task_progress>{"complete":true}</task_progress>""", 4)
        assertFalse(tracker.plan.complete)
        assertEquals(setOf(1, 2), tracker.state(4)?.goals?.confirmed)

        tracker.accept("""<task_progress>{"confirmed":[{"id":3,"evidence":"到账记录显示领取成功"}]}</task_progress>""", 5)
        assertTrue(tracker.plan.complete)
        assertEquals(setOf(1, 2, 3), tracker.state(5)?.goals?.confirmed)
    }

    @Test fun softRefRematchesDynamicCountdownWithout1msRefExpired() = runTest {
        val s1 = ScreenSnapshot(
            snapshotId = "p1",
            packageName = "com.video.app",
            elements = listOf(
                el("@e1", "主页", 200, 920, "home_tab"),
                el("@e2", "搜索", 500, 80, "search_btn"),
                el("@e3", "跳过 3s", 900, 90, "skip_ad"),
            ),
            width = 1080,
            height = 2400,
        )
        // 倒计时文本变成 "跳过 2s"，且列表新增了动态浮窗导致端口 @e3 -> @e4
        val s2 = ScreenSnapshot(
            snapshotId = "p2",
            packageName = "com.video.app",
            elements = listOf(
                el("@e1", "主页", 200, 920, "home_tab"),
                el("@e2", "搜索", 500, 80, "search_btn"),
                el("@e3", "金币 +12", 120, 300, "coin_bubble"),
                el("@e4", "跳过 2s", 900, 92, "skip_ad"),
            ),
            width = 1080,
            height = 2400,
        )
        val screen = DynamicTapScreen(listOf(s1, s2))
        val d = toolDispatcher(screen, stableRefs = true)
        d.execute(Part.ToolCall("o1", "phone_observe", "{}"))
        d.execute(Part.ToolCall("o2", "phone_list_elements", "{}"))
        val res = d.execute(Part.ToolCall("t1", "phone_tap", """{"ref":"@e3","snapshotId":"p1"}"""))
        assertEquals("true", res.content["ok"]?.jsonPrimitive?.content)
        assertEquals(listOf("@e4@p2"), screen.tapRefCalls)
    }

    @Test fun softRefFallsBackToSafeCoordinateWhenPortRefRacesOnSteadyPage() = runTest {
        val s1 = ScreenSnapshot(
            snapshotId = "p1",
            packageName = "com.feed.app",
            elements = listOf(
                el("@e1", "推荐", 200, 100, "tab_rec"),
                el("@e2", "关注", 400, 100, "tab_follow"),
                el("@e3", "领金币", 860, 620, "coin_btn"),
            ),
            width = 1000,
            height = 2000,
        )
        val s2 = ScreenSnapshot(
            snapshotId = "p2",
            packageName = "com.feed.app",
            elements = listOf(
                el("@e1", "推荐", 200, 100, "tab_rec"),
                el("@e2", "关注", 400, 100, "tab_follow"),
            ),
            width = 1000,
            height = 2000,
        )
        val screen = DynamicTapScreen(listOf(s1, s2))
        val d = toolDispatcher(screen, stableRefs = true)
        d.execute(Part.ToolCall("o1", "phone_observe", "{}"))
        d.execute(Part.ToolCall("o2", "phone_list_elements", "{}"))
        val res = d.execute(Part.ToolCall("t1", "phone_tap", """{"ref":"@e3","snapshotId":"p1"}"""))
        assertEquals("true", res.content["ok"]?.jsonPrimitive?.content)
        assertEquals(true, res.content["softRelocated"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(1, screen.tapXYCalls.size)
    }

    @Test fun softRefStillRejectsWhenTopPackageSwitches() {
        val st = RefStabilizer("p")
        val s1 = ScreenSnapshot(
            snapshotId = "raw1",
            packageName = "com.app.one",
            elements = listOf(el("@e1", "确定", 500, 500, "ok_btn")),
            width = 1080,
            height = 2400,
        )
        val s2 = ScreenSnapshot(
            snapshotId = "raw2",
            packageName = "com.app.two",
            elements = listOf(el("@e1", "取消", 500, 500, "cancel_btn")),
            width = 1080,
            height = 2400,
        )
        val m1 = st.next(s1)
        st.next(s2)
        val resolved = st.resolveSoft(m1.elements.single().ref, m1.snapshotId)
        assertTrue(resolved is SoftResolved.Stale)
    }

    @Test fun uiTreeNoiseFilterNormalizesProgressAndCountdowns() {
        assertEquals("#progress", UiTreeNoiseFilter.normalizeForTreeHash("android.widget.ProgressBar", "42%"))
        assertEquals("#noise", UiTreeNoiseFilter.normalizeForTreeHash("android.widget.TextView", "01:25"))
        assertNotEquals(
            UiTreeNoiseFilter.normalizeForTreeHash("android.widget.Button", "确认支付"),
            UiTreeNoiseFilter.normalizeForTreeHash("android.widget.Button", "取消"),
        )
        assertEquals(
            UiTreeNoiseFilter.stripDynamicNoise("跳过 3s"),
            UiTreeNoiseFilter.stripDynamicNoise("跳过 2s"),
        )
    }

    @Test fun somMergerDeduplicatesByIouAndFormatsCoordinates() {
        val treeEls = listOf(
            el("@e1", "开始游戏", 500, 720, "start_btn"),
        )
        // 与 @e1 高度重合的 OCR 框应被 NMS 去重，非重合 OCR 与 ICON 保留并编号
        val ocr = listOf(
            VisibleTextLine("开始游戏", listOf(462, 692, 538, 748), 0.96f),
            VisibleTextLine("换区", listOf(420, 800, 580, 850), 0.93f),
        )
        val icons = listOf(
            IconBox(listOf(460, 690, 540, 750), 0.9f), // overlaps TREE @e1 -> suppressed
            IconBox(listOf(880, 40, 950, 110), 0.85f), // standalone icon -> kept
        )
        val boxes = SomAnnotator.merge(treeEls, ocr, icons)
        assertEquals(3, boxes.size)
        assertEquals(SomSource.ICON, boxes[0].source)
        assertEquals("开始游戏", boxes[1].label)
        assertEquals("换区", boxes[2].label)
        val formatted = SomAnnotator.formatStructuredElements(boxes)
        assertTrue(formatted.contains("""[2] "开始游戏" (500, 720)"""))
        assertTrue(formatted.contains("""[3] "换区" (500, 825)"""))
    }

    @Test fun emptyOrSurfaceViewTreeTriggersOcrAndSomAndAllowsSomIdTap() = runTest {
        val surfaceWindow = UiWindowTree(
            id = 1,
            type = "application",
            layer = 0,
            title = "王者荣耀",
            packageName = "com.tencent.tmgp.sgame",
            active = true,
            focused = true,
            nodes = listOf(
                UiTreeNode(
                    role = "SurfaceView",
                    bounds = listOf(0, 0, 999, 999),
                ),
            ),
        )
        val gameSnap = ScreenSnapshot(
            snapshotId = "g1",
            packageName = "com.tencent.tmgp.sgame",
            elements = emptyList(),
            width = 2400,
            height = 1080,
            hasWindow = false,
            unreadableApp = "com.tencent.tmgp.sgame",
            windows = listOf(surfaceWindow),
        )
        val screen = DynamicTapScreen(listOf(gameSnap, gameSnap)).apply {
            ocrLines = listOf(
                VisibleTextLine("开始游戏", listOf(420, 680, 580, 760), 0.95f),
                VisibleTextLine("换区", listOf(440, 800, 560, 860), 0.92f),
            )
            detectedIcons = listOf(
                IconBox(listOf(910, 30, 970, 90), 0.88f),
            )
        }
        val d = toolDispatcher(screen, visionEnabled = true)
        val obs = d.execute(Part.ToolCall("o1", "phone_observe", "{}"))
        assertEquals("true", obs.content["ok"]?.jsonPrimitive?.content)
        assertNotEquals("false", obs.content["readable"]?.jsonPrimitive?.content)
        val somArr = obs.content["somElements"]?.jsonArray
        assertNotNull(somArr)
        assertEquals(3, somArr!!.size)
        val somText = obs.content["somText"]?.jsonPrimitive?.content.orEmpty()
        assertTrue(somText.contains("开始游戏"))
        assertTrue(somText.contains("换区"))
        assertTrue(screen.somAnnotated)

        // 直接按 somId=2 点击“开始游戏”
        val startBoxId = somArr.first { it.jsonObject["label"]?.jsonPrimitive?.content == "开始游戏" }
            .jsonObject["id"]!!.jsonPrimitive.content.toInt()
        val tapRes = d.execute(Part.ToolCall("t1", "phone_tap", """{"somId":$startBoxId}"""))
        assertEquals("true", tapRes.content["ok"]?.jsonPrimitive?.content)
        assertFalse(screen.tapXYCalls.isEmpty())
    }
}
