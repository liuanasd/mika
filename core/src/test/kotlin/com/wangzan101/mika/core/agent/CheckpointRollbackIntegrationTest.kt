package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.run.record.RunSink
import com.wangzan101.mika.core.screen.uistate.ActionResult
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement
import com.wangzan101.mika.core.testing.answerReply
import com.wangzan101.mika.core.tool.FakeScreen
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CheckpointRollbackIntegrationTest {
    private class RouteScreen(
        private val inner: FakeScreen = FakeScreen().apply { png = null },
        private val uncertainFirstTap: Boolean = false,
        private val unexpectedBack: Boolean = false,
    ) : ScreenPort by inner {
        private var page = "Home"
        val actions = mutableListOf<String>()

        private fun tree(id: String): ScreenSnapshot {
            val target = when (page) {
                "Home" -> "Folder"
                "Folder" -> "Article"
                else -> "Folder"
            }
            val role = if (page == "Home" && uncertainFirstTap) "button" else "link"
            return ScreenSnapshot(id, "sample.app", listOf(
                UiElement("@e1", "text", page, 540, 110, listOf(30, 15, 970, 75), "sample.app:id/title", false, false, false),
                UiElement("@e2", role, target, 540, 290, listOf(30, 80, 970, 140), "sample.app:id/section", true, false, false),
                UiElement("@e3", "button", "Navigate up", 100, 380, listOf(30, 150, 160, 195), "sample.app:id/navigate_up", true, false, false),
            ).filter { page != "Home" || it.ref != "@e3" }, 1080, 2400)
        }

        override suspend fun peek() = tree("peek")
        override suspend fun snapshot() = tree("snap${++inner.snapshots}")

        override suspend fun tapRef(ref: String, snapshotId: String): ActionResult {
            actions += "tap:$page"
            page = if (page == "Folder") "Article" else "Folder"
            return ActionResult.Ok(changed = true)
        }

        override suspend fun pressKey(keyCode: Int): ActionResult {
            actions += "key:$keyCode"
            page = if (unexpectedBack) "Unexpected" else "Home"
            return ActionResult.Ok(changed = true)
        }

        override suspend fun back(): ActionResult = error("Automatic recovery must not use a coordinate fallback")
    }

    private fun model() = FakeModel(
        tap("a", "Folder"), tap("b", "Article"), tap("c", "Folder"), answerReply("结束"),
    )

    private fun tap(id: String, label: String) = ModelReply(
        listOf(Part.ToolCall(id, "phone_tap", """{"element":"$label"}""")), StopReason.ToolUse, null,
    )

    @Test fun cycleBelowCheckpointRunsGuardedBackBeforeReplanning() = runTest {
        val screen = RouteScreen()
        val events = mutableListOf<RunEvent>()
        val model = model()
        val loop = AgentLoop(model, toolDispatcher(screen), "BASE", enablePhoneUiFuse = true,
            sink = object : RunSink { override fun event(e: RunEvent) { events += e } })
        assertTrue(loop.run("检查界面内容") is TaskState.Succeeded)
        assertEquals(listOf("tap:Home", "tap:Folder", "tap:Article", "key:4"), screen.actions)
        assertEquals(4, model.requests.size)
        assertEquals(1, events.filterIsInstance<RunEvent.State>().count { it.name == "phone_exploration_stop" })
    }

    @Test fun refusesRollbackAcrossUnclassifiedTap() = runTest {
        val screen = RouteScreen(uncertainFirstTap = true)
        val loop = AgentLoop(model(), toolDispatcher(screen), "BASE", enablePhoneUiFuse = true)
        assertTrue(loop.run("检查界面内容") is TaskState.Failed)
        assertEquals(listOf("tap:Home", "tap:Folder", "tap:Article"), screen.actions)
    }

    @Test fun unexpectedBackResultStopsWithoutAnotherBackOrModelAction() = runTest {
        val screen = RouteScreen(unexpectedBack = true)
        val model = model()
        val loop = AgentLoop(model, toolDispatcher(screen), "BASE", enablePhoneUiFuse = true)
        assertTrue(loop.run("检查界面内容") is TaskState.Failed)
        assertEquals(listOf("tap:Home", "tap:Folder", "tap:Article", "key:4"), screen.actions)
        assertEquals(3, model.requests.size)
    }
}
