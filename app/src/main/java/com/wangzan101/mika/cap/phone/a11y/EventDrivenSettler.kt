package com.wangzan101.mika.cap.phone.a11y

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow

/**
 * 事件驱动防抖稳定器（Event-Driven Debounce Settler）：
 * 订阅无障碍窗口/内容变更事件流，一旦在 [quietMs] 静默窗口内不再产生新事件即立刻返回，
 * 彻底替代动作后的固定延时等待；最长不超过 [capMs] 兜底放行，防止直播/进度条类页面无限等待。
 *
 * 时间源与休眠函数可注入，支持纯 JVM 单元测试。
 */
object EventDrivenSettler {
    const val DEFAULT_QUIET_MS = 200L
    const val DEFAULT_MIN_WAIT_MS = 60L
    const val DEFAULT_CAP_MS = 1_200L

    data class SettleResult(
        val settled: Boolean,
        val waitedMs: Long,
        val eventsSeen: Int,
    )

    suspend fun awaitSettled(
        events: Flow<Unit>,
        now: () -> Long,
        sleep: suspend (Long) -> Unit,
        quietMs: Long = DEFAULT_QUIET_MS,
        minWaitMs: Long = DEFAULT_MIN_WAIT_MS,
        capMs: Long = DEFAULT_CAP_MS,
    ): SettleResult = coroutineScope {
        val start = now()
        val effectiveCap = capMs.coerceAtLeast(0L)
        if (effectiveCap == 0L) return@coroutineScope SettleResult(settled = true, waitedMs = 0L, eventsSeen = 0)
        val deadline = start + effectiveCap
        val effectiveQuiet = quietMs.coerceAtLeast(10L)
        val effectiveMin = minWaitMs.coerceIn(0L, effectiveCap)

        val signal = Channel<Long>(Channel.CONFLATED)
        var eventsSeen = 0
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            events.collect {
                eventsSeen++
                signal.trySend(now())
            }
        }
        try {
            var lastEventAt = start
            while (true) {
                val cur = now()
                val remainingCap = deadline - cur
                if (remainingCap <= 0L) {
                    return@coroutineScope SettleResult(
                        settled = false,
                        waitedMs = (cur - start).coerceAtLeast(0L),
                        eventsSeen = eventsSeen,
                    )
                }
                val quietNeeded = if (eventsSeen == 0) maxOf(effectiveMin, effectiveQuiet) else effectiveQuiet
                val quietElapsed = (cur - lastEventAt).coerceAtLeast(0L)
                if (quietElapsed >= quietNeeded && (cur - start) >= effectiveMin) {
                    return@coroutineScope SettleResult(
                        settled = true,
                        waitedMs = (cur - start).coerceAtLeast(0L),
                        eventsSeen = eventsSeen,
                    )
                }
                val waitSlice = minOf(quietNeeded - quietElapsed, remainingCap).coerceAtLeast(1L)
                val receivedAt = withTimeoutOrNull(waitSlice) { signal.receive() }
                if (receivedAt != null) {
                    lastEventAt = maxOf(lastEventAt, receivedAt)
                } else if (now() == cur) {
                    // 虚拟时钟单测环境下 withTimeoutOrNull 立刻返回时主动推进时钟
                    sleep(waitSlice)
                }
            }
            @Suppress("UNREACHABLE_CODE")
            SettleResult(settled = false, waitedMs = effectiveCap, eventsSeen = eventsSeen)
        } finally {
            collector.cancel()
            signal.close()
        }
    }
}
