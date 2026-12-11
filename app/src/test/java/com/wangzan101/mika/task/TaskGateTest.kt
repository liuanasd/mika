package com.wangzan101.mika.task

import org.junit.Rule
import com.wangzan101.mika.R
import com.wangzan101.mika.i18n.ChineseTexts
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.core.agent.TaskState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TaskGateTest {
    @get:Rule val texts = ChineseTexts()

    private val locked = MutableStateFlow(false)
    private val shellUp = MutableStateFlow(true)
    private var moveBackCalls = 0
    private var moveBackResult = true
    private val gate = TaskGate(locked, shellUp) { moveBackCalls++; moveBackResult }
    private val reported = mutableListOf<TaskState?>()

    @Test
    fun scheduledStartupWaitsForManualUnlockWithoutInvokingLegacyCallbacks() = runTest {
        locked.value = true
        val scheduled = TaskGate(locked, shellUp,
            unattendedUnlock = { error("automatic unlock is prohibited") },
            recoverUnlockFailure = { error("legacy failure callback is prohibited") },
            onRecoveryFailure = { error("legacy recovery callback is prohibited") },
            waitForUserAtStart = true) { true }
        var recovered: Boolean? = null
        launch { recovered = scheduled.pass { reported += it } }
        runCurrent()
        assertEquals(null, recovered)
        assertEquals(TaskState.Held(TaskGate.LOCKED), reported.last())
        scheduled.resume() // A remote/UI resume is not actual system unlock.
        runCurrent()
        assertEquals(null, recovered)
        locked.value = false
        runCurrent()
        assertEquals(true, recovered)
        assertEquals(null, reported.last())
    }

    @Test
    fun passesImmediatelyWhenNothingBlocks() = runTest {
        gate.pass { reported += it }
        assertEquals(listOf<TaskState?>(null), reported)
    }

    @Test
    fun nonInteractiveWaitsForUnlockThenResumesByItself() = runTest {
        locked.value = LockState.Reading(interactive = false, keyguardLocked = false, deviceLocked = false).locked
        var passed = false
        launch { gate.pass { reported += it }; passed = true }
        runCurrent()
        assertFalse(passed)
        assertEquals(TaskState.Held(TaskGate.LOCKED), reported.last())

        locked.value = LockState.Reading(interactive = true, keyguardLocked = true, deviceLocked = true).locked // 亮屏但还在锁屏界面
        runCurrent()
        assertFalse(passed)
        locked.value = LockState.Reading(interactive = true, keyguardLocked = false, deviceLocked = false).locked
        runCurrent()
        assertTrue(passed)
        assertEquals(null, reported.last())
    }

    @Test
    fun gateRefreshesSystemLockStateBeforeAllowingWrite() = runTest {
        var systemLocked = true
        val refreshed = TaskGate(locked, shellUp, refreshLocked = { locked.value = systemLocked },
            unattendedUnlock = { error("automatic unlock is prohibited") }) { true }
        var recovered: Boolean? = null
        launch { recovered = refreshed.pass { reported += it } }
        runCurrent()
        assertEquals(null, recovered)
        assertEquals(TaskState.Held(TaskGate.LOCKED), reported.last())
        // A stale flow notification must not override a refreshed locked state.
        locked.value = false
        runCurrent()
        assertEquals(null, recovered)
        systemLocked = false
        locked.value = false
        runCurrent()
        assertEquals(true, recovered)
    }

    @Test
    fun cancellationWhileWaitingDoesNotTriggerLegacyUnlockOrResume() = runTest {
        locked.value = true
        val waiting = TaskGate(locked, shellUp, unattendedUnlock = { error("automatic unlock is prohibited") }) { true }
        var finished = false
        val job = launch { waiting.pass { reported += it }; finished = true }
        runCurrent()
        job.cancel()
        runCurrent()
        locked.value = false
        runCurrent()
        assertFalse(finished)
    }

    @Test
    fun movedAwayDoesNotRestoreWhileDeviceIsLocked() = runTest {
        gate.onTaskMovedAway()
        var recovered: Boolean? = null
        launch { recovered = gate.pass { reported += it } }
        runCurrent()
        locked.value = true
        gate.resume()
        runCurrent()
        assertEquals(0, moveBackCalls)
        assertEquals(TaskState.Held(TaskGate.LOCKED), reported.last())
        locked.value = false
        runCurrent()
        assertEquals(1, moveBackCalls)
        assertEquals(true, recovered)
    }

    /** 用户在场的任务中途锁屏、手动解锁回来:关卡同样报锁屏周期,准备好的动作先重读屏。 */
    @Test
    fun attendedRunResumedFromManualUnlockRequiresFreshScreen() = runTest {
        assertFalse(gate.pass { reported += it })
        locked.value = true
        var passed = false
        var needsFreshScreen: Boolean? = null
        launch { needsFreshScreen = gate.pass { reported += it }; passed = true }
        runCurrent()
        assertFalse(passed)
        assertEquals(TaskState.Held(TaskGate.LOCKED), reported.last())
        locked.value = false
        runCurrent()
        assertTrue(passed)
        assertEquals(true, needsFreshScreen)
    }

    @Test
    fun movedAwayPausesUntilUserContinuesThenMovesBack() = runTest {
        gate.resume() // 暂停之前的「继续」不算数
        gate.onTaskMovedAway()
        var passed = false
        launch { gate.pass { reported += it }; passed = true }
        runCurrent()
        assertFalse(passed)
        assertEquals(TaskState.Held(TaskGate.paused(TaskGate.MOVED_AWAY)), reported.last())
        assertEquals(0, moveBackCalls)

        gate.resume()
        runCurrent()
        assertTrue(passed)
        assertEquals(1, moveBackCalls)

        // 挪回来之后不再暂停
        reported.clear()
        gate.pass { reported += it }
        assertEquals(listOf<TaskState?>(null), reported)
    }

    /** 用户在借出的页面上动手:不论哪种屏都停下,点「继续」当场放行;之前的「继续」不算,也不挪任何东西。 */
    @Test
    fun userOnPagePausesAnyStepUntilContinue() = runTest {
        gate.onUserOnPage()
        assertTrue(gate.userOnPagePending)
        var passed = false
        launch { gate.pass({ false }) { reported += it }; passed = true }
        runCurrent()
        assertFalse(passed)
        assertEquals(TaskState.Held(TaskGate.paused(TaskGate.USER_ON_PAGE)), reported.last())
        gate.resume()
        runCurrent()
        assertTrue(passed)
        assertFalse(gate.userOnPagePending)
        assertEquals(0, moveBackCalls)
        // 还没走到关卡就点了继续:不再停
        gate.onUserOnPage()
        gate.resume()
        reported.clear()
        gate.pass { reported += it }
        assertEquals(listOf<TaskState?>(null), reported)
    }

    @Test
    fun failedMoveBackStaysPaused() = runTest {
        moveBackResult = false
        gate.onTaskMovedAway()
        var passed = false
        launch { gate.pass { reported += it }; passed = true }
        runCurrent()
        gate.resume()
        runCurrent()
        assertFalse(passed)
        assertEquals(TaskState.Held(TaskGate.paused(TaskGate.MOVE_BACK_FAILED)), reported.last())

        moveBackResult = true
        gate.resume()
        runCurrent()
        assertTrue(passed)
    }

    @Test
    fun helperLossPausesUntilBackAndUserContinues() = runTest {
        shellUp.value = false
        var passed = false
        launch { gate.pass { reported += it }; passed = true }
        runCurrent()
        assertEquals(TaskState.Held(TaskGate.paused(TaskGate.SHELL_DOWN)), reported.last())

        gate.resume() // 助手还没恢复:继续无效
        runCurrent()
        assertFalse(passed)

        shellUp.value = true
        runCurrent()
        assertFalse(passed) // 恢复了也要等用户点继续
        gate.resume()
        runCurrent()
        assertTrue(passed)
    }

    @Test
    fun movedAwayMeansOnMainAndNotOnAgentDisplay() {
        assertTrue(DeviceStateWatcher.isMovedAway(agentTop = 5, mainTop = 7, taskId = 7))
        assertFalse(DeviceStateWatcher.isMovedAway(agentTop = 7, mainTop = 3, taskId = 7))
        // Agent 自己关掉了 App:不在任何屏最上面,不算被拿走
        assertFalse(DeviceStateWatcher.isMovedAway(agentTop = -1, mainTop = 3, taskId = 7))
        assertFalse(DeviceStateWatcher.isMovedAway(agentTop = -1, mainTop = -1, taskId = -1))
    }

    @Test
    fun continueTappedRightAsPauseIsShownIsNotLost() = runTest {
        gate.onTaskMovedAway()
        var passed = false
        // 通知一显示「已暂停」用户就点了继续:点击发生在 setWaiting 回调期间
        launch {
            gate.pass { reported += it; if (it is TaskState.Held && moveBackCalls == 0) gate.resume() }
            passed = true
        }
        runCurrent()
        assertTrue(passed)
        assertEquals(1, moveBackCalls)
    }

    @Test
    fun exposesPendingMoveForImmediateNotice() {
        assertFalse(gate.movedAwayPending)
        gate.onTaskMovedAway()
        assertTrue(gate.movedAwayPending)
    }

    @Test
    fun continueTappedAfterMoveDetectedButBeforeGateCounts() = runTest {
        // 发现被挪走后通知立即显示暂停;用户在 Agent 走到 gate 之前就点了继续
        gate.onTaskMovedAway()
        gate.resume()
        gate.pass { reported += it }
        assertEquals(1, moveBackCalls)
        assertEquals(null, reported.last())
    }

    /** Web/sandbox steps do not need the shell, virtual display move-back, or phone screen unlock. */
    @Test
    fun shellMovedAwayAndLockedOnlyCheckedForPhoneSteps() = runTest {
        shellUp.value = false
        gate.onTaskMovedAway()
        locked.value = true
        gate.pass({ false }) { reported += it }
        assertEquals(listOf<TaskState?>(null), reported)

        var passed = false
        launch { gate.pass({ true }) { reported += it }; passed = true }
        runCurrent()
        assertFalse(passed)
        assertEquals(TaskState.Held(TaskGate.paused(TaskGate.SHELL_DOWN)), reported.last())
        coroutineContext.cancelChildren()
    }

    @Test
    fun lockedScreenOnlyBlocksPhoneStepsWithoutAnyUnlockAttempt() = runTest {
        val unattended = TaskGate(locked, shellUp, unattendedUnlock = { error("automatic unlock is prohibited") }) { true }
        locked.value = true
        assertFalse(unattended.pass({ false }) { reported += it })
        var recovered: Boolean? = null
        launch { recovered = unattended.pass({ true }) { reported += it } }
        runCurrent()
        assertEquals(null, recovered)
        assertEquals(TaskState.Held(TaskGate.LOCKED), reported.last())
        locked.value = false
        runCurrent()
        assertEquals(true, recovered)
    }
}
