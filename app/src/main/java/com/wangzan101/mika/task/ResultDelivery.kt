package com.wangzan101.mika.task

import com.wangzan101.mika.chat.SharedFile
import com.wangzan101.mika.core.run.Channel
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.DeliveryState
import com.wangzan101.mika.core.run.Outbox

/** Text and exported images have independent receipts; an uncertain image is never resent on recovery. */
internal object ResultDelivery {
    private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "webp")

    suspend fun prepare(outbox: Outbox, channel: Channel, peer: ChannelPeer, result: Delivery.Result, files: List<SharedFile>): Outbox.Prepared {
        require(channel.id == peer.channelId && !result.restored)
        val images = if (!channel.supportsImages) emptyList() else files
            .filter { it.name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS }
            .distinctBy { it.uri }
            .mapIndexed { index, file ->
                Delivery.Image("${result.id}:image:$index", result.threadId, file.uri, file.name, file.size, file.sha256)
            }
        return outbox.prepare(peer, listOf(result) + images)
    }

    /** No retry by stored ID, no attachment discovery by prefix and no extra notice on partial send. */
    suspend fun send(
        outbox: Outbox, channel: Channel, peer: ChannelPeer, result: Delivery.Result,
        batch: Outbox.Prepared? = null, current: () -> Boolean = { false },
    ): DeliveryState {
        if (batch == null || result.restored || batch.first != result) return DeliveryState.Uncertain
        return outbox.deliverPrepared(channel, peer, batch, current)
    }
}
