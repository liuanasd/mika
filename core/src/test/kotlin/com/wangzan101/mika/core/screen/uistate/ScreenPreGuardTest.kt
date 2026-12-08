package com.wangzan101.mika.core.screen.uistate

import com.wangzan101.mika.core.agent.UserExchange
import com.wangzan101.mika.core.screen.vision.SomBox
import com.wangzan101.mika.core.screen.vision.SomSource
import com.wangzan101.mika.core.screen.visual.Shots
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenPreGuardTest {
    @Test
    fun toPxSafeAgainstZeroAndOutOfRangeCoords() {
        assertEquals(0, toPx(500, 0))
        assertEquals(0, toPx(-20, 1080))
        assertEquals(1079, toPx(1200, 1080))
        assertEquals(1079, toPx(999, 1080))
    }

    @Test
    fun invalidateAfterTakeoverClearsOldSnapshotsAndMarksStale() {
        val fakePort = object : ScreenPort {
            override val appAccess = com.wangzan101.mika.core.device.access.AppAccessPolicy.ALLOW
            override val splashMemory = SplashMemory.None
            override suspend fun snapshot() = ScreenSnapshot("p1", "com.demo", emptyList(), 1080, 2400)
            override suspend fun peek() = snapshot()
            override suspend fun screenshotPng(): ByteArray? = null
            override suspend fun readVisibleText(): List<VisibleTextLine>? = null
            override suspend fun tapRef(ref: String, snapshotId: String) = ActionResult.Ok()
            override suspend fun tapXY(x: Int, y: Int) = ActionResult.Ok()
            override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = ActionResult.Ok()
            override suspend fun typeText(ref: String?, snapshotId: String?, text: String) = ActionResult.Ok()
            override suspend fun clearText(ref: String?, snapshotId: String?) = ActionResult.Ok()
            override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean) = ActionResult.Ok()
            override suspend fun back() = ActionResult.Ok()
            override suspend fun pressKey(keyCode: Int) = ActionResult.Ok()
            override suspend fun openApp(packageName: String, cold: Boolean) = ActionResult.Ok()
            override suspend fun listApps() = emptyList<Pair<String, String>>()
            override suspend fun systemAction(action: SystemAction) = SystemActionResult(ActionResult.Ok())
            override suspend fun waitStable(timeoutMs: Long) = true
            override fun uiChanges() = kotlinx.coroutines.flow.emptyFlow<Unit>()
        }
        val surface = Surface(ScreenFamily("phone", "p"), fakePort, { it }, "target")
        val session = ScreenSession(surface, stableRefs = true, visionEnabled = true, recordFrames = false, lastRead = { null }, shots = Shots())
        session.lastSnapshot = ScreenSnapshot("p1", "com.demo", emptyList(), 1080, 2400)
        session.lastSomBoxes = listOf(SomBox(1, "按钮", listOf(10, 10, 50, 50), SomSource.TREE))
        val (locRef, locSnap) = session.located.put(100, 200, 1L)

        session.invalidateAfterTakeover()

        assertNull(session.lastSnapshot)
        assertNull(session.located.get(locRef, locSnap))
        assertTrue(session.lastSomBoxes.isEmpty())
        assertTrue(session.stale)
        assertTrue(UserExchange.HANDBACK_NOTE.contains("先观察当前最新屏幕"))
    }
}
