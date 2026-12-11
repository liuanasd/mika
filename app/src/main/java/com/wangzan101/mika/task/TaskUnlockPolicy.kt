package com.wangzan101.mika.task

import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.RunOrigin

/** Legacy ABI: no task origin may authorize automatic device unlock. Do not evaluate old permission callbacks. */
@Suppress("UNUSED_PARAMETER")
internal fun taskUnlockAuthorization(
    origin: RunOrigin,
    peer: ChannelPeer?,
    localUnlockEnabled: () -> Boolean = { false },
    remoteUnlockEnabled: () -> Boolean = { false },
    canUnlockWechat: (ChannelPeer?) -> Boolean,
): (() -> Boolean)? = null
