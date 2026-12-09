package com.wangzan101.mika.task

import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.RunOrigin
import com.wangzan101.mika.wechat.WechatChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskUnlockPolicyTest {
    private val peer = ChannelPeer(WechatChannel.ID, "owner", "thread")

    @Test fun scheduledTasksNeverUnlockOrResolveWechat() {
        val authorized = taskUnlockAuthorization(RunOrigin.Trigger, null, { true }, { true }) {
            error("A scheduled task must not initialize WeChat")
        }

        assertNull(authorized)
    }

    @Test fun otherTaskOriginsCannotUseWechatPermission() {
        for (origin in listOf(RunOrigin.Ui, RunOrigin.Mcp, RunOrigin.Child)) {
            assertNull(taskUnlockAuthorization(origin, peer) {
                error("$origin must not read WeChat permission")
            })
        }
    }

    @Test fun missingOrOtherChannelPeersNeverResolveWechat() {
        for (candidate in listOf(null, peer.copy(channelId = "local"), peer.copy(channelId = "mcp"))) {
            assertNull(taskUnlockAuthorization(RunOrigin.Channel, candidate) {
                error("A non-WeChat peer must not read WeChat permission")
            })
        }
    }

    @Test fun grantingPermissionLaterDoesNotChangeAManualWaitIntoAnUnlockAttempt() {
        var allowed = false
        var checks = 0
        val canUnlock: (ChannelPeer?) -> Boolean = { checks++; allowed }
        val waitingTask = taskUnlockAuthorization(RunOrigin.Channel, peer, canUnlockWechat = canUnlock)
        assertNull(waitingTask)
        assertEquals(1, checks)

        allowed = true
        assertNull(waitingTask)
        assertEquals(1, checks)
        val nextTask = taskUnlockAuthorization(RunOrigin.Channel, peer, canUnlockWechat = canUnlock)
        assertTrue(requireNotNull(nextTask).invoke())
    }

    /** Ui 任务跟着本机开关走:判定 lambda 每次调用都重查,不缓存开跑那一刻的值。 */
    @Test fun uiTasksFollowTheLocalUnlockSwitchInRealTime() {
        var on = true
        var checks = 0
        val authorized = requireNotNull(taskUnlockAuthorization(RunOrigin.Ui, null, localUnlockEnabled = {
            checks++
            on
        }) {
            error("Ui tasks must not read WeChat permission")
        })
        assertTrue(authorized())
        on = false
        assertFalse(authorized())
        on = true
        assertTrue(authorized())
        assertEquals(4, checks)
    }

    /** Mcp 任务只跟远程开关走:本机开关开着也不算;远程开关开着时判定每次重查。 */
    @Test fun mcpTasksFollowTheRemoteUnlockSwitch() {
        assertNull(taskUnlockAuthorization(RunOrigin.Mcp, null, localUnlockEnabled = { true }, remoteUnlockEnabled = { false }) {
            error("Mcp tasks must not read WeChat permission")
        })
        var on = true
        val authorized = requireNotNull(taskUnlockAuthorization(RunOrigin.Mcp, null, remoteUnlockEnabled = { on }) {
            error("Mcp tasks must not read WeChat permission")
        })
        assertTrue(authorized())
        on = false
        assertFalse(authorized())
    }

    @Test fun childTasksStayUnauthorizedWhateverTheSwitchesSay() {
        assertNull(taskUnlockAuthorization(RunOrigin.Child, null, localUnlockEnabled = { true }, remoteUnlockEnabled = { true }) {
            error("Child tasks must not read WeChat permission")
        })
    }

    @Test fun authorizedWechatTaskRechecksItsPeerAfterPermissionIsRevoked() {
        var allowed = true
        val checkedPeers = mutableListOf<ChannelPeer?>()
        val authorized = requireNotNull(taskUnlockAuthorization(RunOrigin.Channel, peer) {
            checkedPeers += it
            allowed
        })
        assertEquals(listOf(peer), checkedPeers)
        assertTrue(authorized())

        allowed = false
        assertFalse(authorized())
        assertEquals(listOf(peer, peer, peer), checkedPeers)
    }
}
