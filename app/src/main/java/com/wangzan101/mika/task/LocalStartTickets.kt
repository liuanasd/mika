package com.wangzan101.mika.task

import android.os.SystemClock
import com.wangzan101.mika.core.run.ExecutionMode
import java.util.UUID

/**
 * Legacy local UI entry only. Neither system intent redelivery nor a fallback
 * startService call can mint a second submission. The actual request and
 * account/STOP epoch stay in memory and cannot be restored after process loss.
 * An admitted request is still subject to the normal Relay and device guards.
 */
internal object LocalStartTickets {
    data class Request(
        val goal: String,
        val conversation: String?,
        val messageId: String?,
        val brief: String?,
        val mode: ExecutionMode,
        val owner: Any,
    )

    private const val TTL_MS = 30_000L
    private const val MAX_LIVE = 16
    private val requests = linkedMapOf<String, Pair<Long, Request>>()

    @Synchronized fun reserve(request: Request): String? {
        val now = SystemClock.elapsedRealtime()
        requests.entries.removeAll { now - it.value.first !in 0L until TTL_MS }
        if (requests.size >= MAX_LIVE || request.goal.isBlank() || request.goal.length > 16_384 ||
            (request.brief?.length ?: 0) > 16_384 || (request.conversation?.length ?: 0) > 512 ||
            (request.messageId?.length ?: 0) > 512) return null
        val id = UUID.randomUUID().toString()
        requests[id] = now to request
        return id
    }

    @Synchronized fun take(id: String?): Request? {
        val (issued, request) = requests.remove(id ?: return null) ?: return null
        return request.takeIf { SystemClock.elapsedRealtime() - issued in 0L until TTL_MS }
    }

    @Synchronized fun invalidate(): Boolean {
        val pending = requests.isNotEmpty()
        requests.clear()
        return pending
    }
}
