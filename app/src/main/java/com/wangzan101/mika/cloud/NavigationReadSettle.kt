package com.wangzan101.mika.cloud

// Only inspect() can classify a failed read as a generation-only race after proving
// original owner, focused window, full native frame, target, and non-obscuration.
internal class NavigationReadRace(val original: PlanHalt) : Exception(original)

/** Contains ONLY the snapshot read. No reservation, action, native handoff or gesture. */
internal suspend fun <T> settleNavigationRead(
    expires: Long, now: () -> Long, pause: suspend (Long) -> Unit, read: suspend (recheck: Boolean) -> T,
): T {
    var retries = 0
    while (true) {
        planRequire(now() < expires, "EXPIRED_FRAME", "\u52a8\u4f5c\u5df2\u8fc7\u671f\uff0c\u672a\u6267\u884c\u3002")
        try {
            return read(retries != 0)
        } catch (race: NavigationReadRace) {
            // Fail closed; no extended authority if the quiet period would consume the lease.
            if (retries >= 2 || expires - now() <= 80L) throw race.original
            retries++
            pause(80L)
        }
    }
}
