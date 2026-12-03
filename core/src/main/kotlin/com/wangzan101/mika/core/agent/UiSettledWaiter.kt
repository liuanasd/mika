package com.wangzan101.mika.core.agent

import kotlinx.coroutines.delay

class UiSettledWaiter(
    val pollMs: Long = 100L,
    val stableMs: Long = 300L,
    val timeoutMs: Long = 3000L,
    val delayFn: suspend (Long) -> Unit = { delay(it) },
    val clock: () -> Long = System::currentTimeMillis,
) {
    sealed interface Result {
        data class Settled(val waitedMs: Long) : Result
        data class Timeout(val waitedMs: Long) : Result
    }

    suspend fun awaitSettled(isSettled: () -> Boolean): Result {
        val start = clock()
        var stableSince: Long? = null
        while (true) {
            val now = clock()
            if (isSettled()) {
                if (stableSince == null) stableSince = now
                if (now - stableSince >= stableMs) return Result.Settled(now - start)
            } else {
                stableSince = null
            }
            val waited = now - start
            if (waited >= timeoutMs) return Result.Timeout(waited)
            delayFn(pollMs)
        }
    }
}
