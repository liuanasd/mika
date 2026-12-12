package com.wangzan101.mika.core.model

import kotlinx.coroutines.currentCoroutineContext
import okhttp3.RequestBody
import okio.BufferedSink
import java.net.ProtocolException
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * One logical call, including adapter-internal resends. A model group,
 * failover or accounting wrapper passes the exact same [staticOnly] list.
 * A copied list, unrelated nested call or unaware adapter sees no live tools.
 * No provider is cached on the model (which may be shared between tasks).
 */
internal class RequestToolOffers(
    stable: List<ToolSpec>,
    val reservedToolTokens: Int,
    private val probe: () -> List<ToolSpec>,
    private val render: (List<ToolSpec>) -> List<ToolSpec>,
) : AbstractCoroutineContextElement(Key) {
    // Even the empty list needs a unique identity, not a shared emptyList().
    val staticOnly: List<ToolSpec> = Collections.unmodifiableList(ArrayList(stable))
    var latest: List<ToolSpec> = staticOnly
        private set

    private fun snapshot(): PayloadTools {
        val recheck = probe
        val raw = recheck()
        val selected = render(raw)
        latest = selected
        // Recheck raw registry identities, never compact copies or names.
        // Only this read-only probe (not the renderer) runs on the HTTP thread.
        return PayloadTools(selected) {
            val now = recheck()
            now.size == raw.size && now.indices.all { now[it] === raw[it] }
        }
    }

    companion object Key : CoroutineContext.Key<RequestToolOffers> {
        fun bound(context: CoroutineContext, tools: List<ToolSpec>) =
            context[RequestToolOffers]?.takeIf { it.staticOnly === tools }

        suspend fun forPayload(tools: List<ToolSpec>): PayloadTools =
            bound(currentCoroutineContext(), tools)?.snapshot() ?: PayloadTools(tools)
    }
}

/** Freeze exactly one serialization. Never replay live tool declarations
 * from an already built HTTP body; if the offer changes while queued, refuse
 * before writing the body. Any normal adapter retry builds its own snapshot. */
internal class PayloadTools(val specs: List<ToolSpec>, private val current: (() -> Boolean)? = null) {
    fun guard(body: RequestBody): RequestBody = current?.let { GuardedBody(body, it) } ?: body

    private class GuardedBody(private val body: RequestBody, check: () -> Boolean) : RequestBody() {
        private val pending = AtomicReference<(() -> Boolean)?>(check)
        override fun contentType() = body.contentType()
        override fun contentLength() = body.contentLength()
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) {
            val check = pending.getAndSet(null)
            if (check == null || !runCatching { check() }.getOrDefault(false)) {
                throw ProtocolException("tool offer no longer current")
            }
            body.writeTo(sink)
        }
    }
}
