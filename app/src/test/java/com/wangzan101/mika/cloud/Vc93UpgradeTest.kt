package com.wangzan101.mika.cloud

import android.graphics.Rect
import android.view.Display
import com.wangzan101.mika.cap.phone.a11y.TouchRoutePolicy
import com.wangzan101.mika.capsule.ISLAND_INTERACTION_BOOST_MS
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class Vc93UpgradeTest {

    @Test
    fun transientScreenErrorsRecoverInsteadOfHalting() {
        assertTrue("SCREEN_CHANGED" in V2PlanEngine.TRANSIENT_SCREEN_REASONS)
        assertTrue("STALE_FRAME" in V2PlanEngine.TRANSIENT_SCREEN_REASONS)
        assertTrue("UNSTABLE_SCREEN" in V2PlanEngine.TRANSIENT_SCREEN_REASONS)
        assertTrue(V2PlanEngine.MAX_TRANSIENT_SCREEN_RETRIES >= 6)
    }

    @Test
    fun antiBanZeroDelayForOrdinaryActionsAndPacedOnlyForOutboundDelivery() {
        val controller = AntiBanController(rng = Random(42))
        assertEquals(0L, controller.preActionDelayMs(true, "tap", "关闭"))
        assertEquals(0L, controller.preActionDelayMs(true, "tap", "搜索"))
        assertEquals(0L, controller.preActionDelayMs(true, "scroll", ""))
        assertEquals(0L, controller.preActionDelayMs(true, "swipe", ""))
        assertEquals(0L, controller.preActionDelayMs(true, "back", ""))
        assertEquals(0L, controller.preActionDelayMs(true, "input_text", "C++ 实习生"))

        val deliveryDelay = controller.preActionDelayMs(true, "tap", "立即沟通")
        assertTrue("Expected delivery dwell in 3500..7500ms, got $deliveryDelay",
            deliveryDelay in AntiBanController.DELIVERY_READ_MIN_MS..AntiBanController.DELIVERY_READ_MAX_MS)
        assertEquals(0L, controller.preActionDelayMs(false, "tap", "立即沟通"))
    }

    @Test
    fun planProposalDecodesFullGesturesAndMultiTouch() {
        val frame = PlanFrame(
            pkg = "com.example.game",
            version = "100",
            stamp = "stamp1",
            window = 1,
            generation = 1L,
            items = listOf(
                PlanControl(
                    ref = "e1", resource = "", text = "开始游戏", role = "TextView",
                    clickable = false, editable = false, scrollable = false,
                    hint = "", checked = null, search = false, path = "0",
                    protectedParent = false, actionLabel = "",
                ),
            ),
            id = "0123456789abcdef0123456789abcdef",
            boundDisplay = 2,
        )
        assertTrue("double_tap" in frame.caps)
        assertTrue("drag" in frame.caps)
        assertTrue("multi_touch" in frame.caps)
        assertTrue("home" in frame.caps)
        assertTrue("observe" in frame.caps)

        val taskId = "task_0123456789abcdef0123456789abcdef"
        val actId = "act_0123456789abcdef0123456789abcdef"

        fun base(actionType: String, extra: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap()): JsonObject =
            buildJsonObject {
                put("task_id", taskId)
                put("step", 2)
                put("frame_id", frame.id)
                put("action_id", actId)
                put("action_type", actionType)
                put("ttl_ms", 60_000)
                extra.forEach { (k, v) -> put(k, v) }
            }

        val dt = PlanProposal(base("double_tap", mapOf("x" to JsonPrimitive(420), "y" to JsonPrimitive(610))), taskId, frame, 2)
        assertEquals(420, dt.x)
        assertEquals(610, dt.y)

        val drag = PlanProposal(
            base("drag", mapOf(
                "x" to JsonPrimitive(180), "y" to JsonPrimitive(780),
                "x2" to JsonPrimitive(320), "y2" to JsonPrimitive(650),
                "duration_ms" to JsonPrimitive(550),
            )),
            taskId, frame, 2,
        )
        assertEquals(180, drag.x)
        assertEquals(320, drag.x2)
        assertEquals(550, drag.durationMs)

        val strokes = buildJsonArray {
            add(buildJsonObject {
                put("points", buildJsonArray {
                    add(buildJsonObject { put("x", 200); put("y", 800) })
                    add(buildJsonObject { put("x", 320); put("y", 720) })
                })
                put("start_ms", 0)
                put("duration_ms", 450)
            })
            add(buildJsonObject {
                put("points", buildJsonArray {
                    add(buildJsonObject { put("x", 840); put("y", 780) })
                })
                put("start_ms", 80)
                put("duration_ms", 90)
            })
        }
        val mt = PlanProposal(base("multi_touch", mapOf("strokes" to strokes)), taskId, frame, 2)
        assertEquals(2, mt.strokes.size)
        assertEquals(80, mt.strokes[1].startMs)

        val home = PlanProposal(base("home"), taskId, frame, 2)
        assertEquals("home", home.type)
    }

    @Test
    fun touchRoutePolicyPrefersShellForGamesLandscapeAndSecondaryDisplayWithHotFallback() {
        // Secondary display with live shell prefers real-finger shell channel
        assertTrue(TouchRoutePolicy.shouldPreferShellTouch(
            displayId = 2, shellAlive = true, carefulApp = false,
            screenWidth = 1080, screenHeight = 2400, hasGameOrCanvasSurface = false,
        ))
        // Main display game/landscape prefers real-finger shell channel
        assertTrue(TouchRoutePolicy.shouldPreferShellTouch(
            displayId = Display.DEFAULT_DISPLAY, shellAlive = true, carefulApp = false,
            screenWidth = 2400, screenHeight = 1080, hasGameOrCanvasSurface = true,
        ))
        // Dead shell immediately hot-falls back to AccessibilityService
        assertFalse(TouchRoutePolicy.shouldPreferShellTouch(
            displayId = 2, shellAlive = false, carefulApp = true,
            screenWidth = 2400, screenHeight = 1080, hasGameOrCanvasSurface = true,
        ))
        // Game press dwell is guaranteed >= 65ms
        assertTrue(TouchRoutePolicy.effectivePressMs(30L, landscape = true, hasGameOrCanvasSurface = true) >= 65L)
        // Coordinate normalization maps [0..1000] safely inside bounds
        assertEquals(540, V33PlanGesture.mapNormAxis(500, 0, 1080))
        assertEquals(1200, V33PlanGesture.mapNormAxis(500, 0, 2400))
        assertEquals(1079, V33PlanGesture.mapNormAxis(1000, 0, 1080))
        assertEquals(0, V33PlanGesture.mapNormAxis(0, 0, 1080))
    }

    @Test
    fun islandFrameRateCoversFullSpringCycle() {
        assertEquals(500L, ISLAND_INTERACTION_BOOST_MS)
    }
}
