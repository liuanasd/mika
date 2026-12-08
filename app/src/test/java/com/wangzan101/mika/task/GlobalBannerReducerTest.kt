package com.wangzan101.mika.task

import com.wangzan101.mika.core.agent.FailKind
import com.wangzan101.mika.core.agent.GateReason
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.cap.phone.SCREEN_SWITCH_CONFIRM_PREFIX
import com.wangzan101.mika.core.run.ExecutionMode
import com.wangzan101.mika.core.safety.gate.ConfirmationRequest
import com.wangzan101.mika.core.safety.gate.IrrevAction
import com.wangzan101.mika.takeover.Takeover
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GlobalBannerReducerTest {
    @Test
    fun derivesRunningStateInMainScreenMode() {
        val banner = GlobalBannerReducer.derive(
            state = TaskState.Running(step = 3, note = "点击设置"),
            takeoverStage = Takeover.Stage.None,
            mode = ExecutionMode.MainScreen,
            goal = "打开设置",
            stepLabel = "Tap",
            startedAtMs = 1000L,
            conversationId = "c1",
            nowMs = 5000L,
        )
        assertTrue(banner is GlobalBannerState.Running)
        banner as GlobalBannerState.Running
        assertEquals(ExecutionMode.MainScreen, banner.mode)
        assertEquals("Tap", banner.stepLabel)
        assertEquals("c1", banner.conversationId)
    }

    @Test
    fun virtualDisplayBlankTakesPrecedenceWithSwitchToMainHint() {
        val banner = GlobalBannerReducer.derive(
            state = TaskState.Running(step = 2, note = "等待画面"),
            takeoverStage = Takeover.Stage.None,
            mode = ExecutionMode.VirtualDisplay,
            goal = "打开银行 App",
            stepLabel = null,
            startedAtMs = 1000L,
            conversationId = "c2",
            blankPackage = "com.example.bank",
        )
        assertTrue(banner is GlobalBannerState.Alert)
        banner as GlobalBannerState.Alert
        assertEquals(AlertKind.VirtualDisplayBlank, banner.kind)
        assertEquals("打开银行 App", banner.retryGoal)
        assertEquals("com.example.bank", banner.blankPackage)
    }

    @Test
    fun derivesCompletedAndErrorStates() {
        val done = GlobalBannerReducer.derive(
            state = TaskState.Succeeded("已发送成功\n第二行详情"),
            takeoverStage = Takeover.Stage.None,
            mode = ExecutionMode.VirtualDisplay,
            goal = "发消息",
            stepLabel = null,
            startedAtMs = 10_000L,
            conversationId = "c3",
            nowMs = 15_000L,
        )
        assertTrue(done is GlobalBannerState.Completed)
        done as GlobalBannerState.Completed
        assertEquals("已发送成功", done.summary)
        assertEquals(5_000L, done.elapsedMs)

        val err = GlobalBannerReducer.derive(
            state = TaskState.Failed("屏幕未就绪", FailKind.Environment),
            takeoverStage = Takeover.Stage.None,
            mode = ExecutionMode.MainScreen,
            goal = "打开设置",
            stepLabel = null,
            startedAtMs = 10_000L,
            conversationId = "c4",
        )
        assertTrue(err is GlobalBannerState.Alert)
        assertEquals(AlertKind.Error, (err as GlobalBannerState.Alert).kind)
    }

    @Test
    fun derivesInteractiveConfirmationAlertForScreenSwitch() {
        val waiting = TaskState.WaitingConfirmation(
            ConfirmationRequest(
                action = IrrevAction.other,
                target = "切换到物理主屏幕",
                content = "虚拟副屏无法正常显示当前画面",
                amount = null,
                app = "${SCREEN_SWITCH_CONFIRM_PREFIX}main",
            ),
        )
        val banner = GlobalBannerReducer.derive(
            state = waiting,
            takeoverStage = Takeover.Stage.None,
            mode = ExecutionMode.VirtualDisplay,
            goal = "打开应用",
            stepLabel = null,
            startedAtMs = 10_000L,
            conversationId = "c5",
            blankPackage = "com.example.bank",
        )
        assertTrue(banner is GlobalBannerState.Alert)
        banner as GlobalBannerState.Alert
        assertEquals(AlertKind.ConfirmationNeeded, banner.kind)
        assertEquals("AI 请求切换到物理主屏幕", banner.title)
        assertEquals("虚拟副屏无法正常显示当前画面", banner.detail)
        assertTrue(banner.confirmationKey != null)
    }

    @Test
    fun derivesPausedAlertWithResumeSupportWhenTaskIsHeldResumable() {
        val paused = TaskState.Held(GateReason("paused", "你在操作这个页面", resumable = true))
        val banner = GlobalBannerReducer.derive(
            state = paused,
            takeoverStage = Takeover.Stage.None,
            mode = ExecutionMode.VirtualDisplay,
            goal = "查消息",
            stepLabel = null,
            startedAtMs = 10_000L,
            conversationId = "c6",
        )
        assertTrue(banner is GlobalBannerState.Alert)
        banner as GlobalBannerState.Alert
        assertEquals(AlertKind.Paused, banner.kind)
        assertEquals("任务已暂停", banner.title)
        assertEquals("你在操作这个页面", banner.detail)
    }

    @Test
    fun takeoverFlowKeepsCompactContinueCapsuleWhenHandedOverThenResumes() {
        val waitingState = TaskState.WaitingTakeover("login", "请在主屏完成登录验证")
        val waitingBanner = GlobalBannerReducer.derive(
            state = waitingState,
            takeoverStage = Takeover.Stage.Waiting,
            mode = ExecutionMode.MainScreen,
            goal = "查看消息",
            stepLabel = null,
            startedAtMs = 10_000L,
            conversationId = "c7",
        ) as GlobalBannerState.Alert
        assertEquals(AlertKind.TakeoverNeeded, waitingBanner.kind)

        val handedOverBanner = GlobalBannerReducer.derive(
            state = waitingState,
            takeoverStage = Takeover.Stage.HandedOver,
            mode = ExecutionMode.MainScreen,
            goal = "查看消息",
            stepLabel = null,
            startedAtMs = 10_000L,
            conversationId = "c7",
        ) as GlobalBannerState.Alert
        assertEquals(AlertKind.TakeoverActive, handedOverBanner.kind)
        assertEquals("等待你处理", handedOverBanner.title)

        val resumedBanner = GlobalBannerReducer.derive(
            state = TaskState.Running(step = 5, note = "观察当前屏幕"),
            takeoverStage = Takeover.Stage.None,
            mode = ExecutionMode.MainScreen,
            goal = "查看消息",
            stepLabel = "观察当前屏幕",
            startedAtMs = 10_000L,
            conversationId = "c7",
        )
        assertTrue(resumedBanner is GlobalBannerState.Running)
    }
}
