package com.wangzan101.mika.task

import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.RunOrigin
import org.junit.Assert.assertNull
import org.junit.Test

class TaskUnlockPolicyTest {
    @Test fun allTaskOriginsRejectLegacyUnlockWithoutConsultingPermissionCallbacks() {
        val peer = ChannelPeer("wechat", "owner", "thread")
        for (origin in listOf(RunOrigin.Trigger, RunOrigin.Ui, RunOrigin.Mcp, RunOrigin.Child, RunOrigin.Channel)) {
            for (candidate in listOf(null, peer)) {
                assertNull(taskUnlockAuthorization(origin, candidate,
                    localUnlockEnabled = { error("legacy local permission must not be consulted") },
                    remoteUnlockEnabled = { error("legacy remote permission must not be consulted") }) {
                    error("legacy channel permission must not be consulted")
                })
            }
        }
    }
}
