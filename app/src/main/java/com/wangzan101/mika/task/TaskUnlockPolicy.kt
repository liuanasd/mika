package com.wangzan101.mika.task

import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.RunOrigin
import com.wangzan101.mika.wechat.WechatChannel

/**
 * 开跑时为定时任务、已授权的微信任务、本机开关开着的界面任务、或「允许远程亮屏与解锁」开着的电脑任务(MCP)提供解锁；
 * 实际解锁时仍重新读取对应授权。子任务永远拿不到解锁授权。
 */
internal fun taskUnlockAuthorization(
    origin: RunOrigin,
    peer: ChannelPeer?,
    localUnlockEnabled: () -> Boolean = { false },
    remoteUnlockEnabled: () -> Boolean = { false },
    canUnlockWechat: (ChannelPeer?) -> Boolean,
): (() -> Boolean)? = when {
    origin == RunOrigin.Trigger -> null // Background alarms must not wake or unlock the physical display.
    origin == RunOrigin.Channel && peer?.channelId == WechatChannel.ID && canUnlockWechat(peer) ->
        ({ canUnlockWechat(peer) })
    origin == RunOrigin.Ui && localUnlockEnabled() -> ({ localUnlockEnabled() })
    // 电脑本来就能用 mika_unlock_device 按同一个开关解锁;交来的任务锁屏时照此自己解锁,不再停在「等待解锁」
    origin == RunOrigin.Mcp && remoteUnlockEnabled() -> ({ remoteUnlockEnabled() })
    else -> null
}
