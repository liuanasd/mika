package com.wangzan101.mika.cloud

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Only in RAM. Public flows do not hold user text. A relay or model cannot enqueue. */
internal class IslandTaskQueue(private val clock: () -> Long) {
    private data class Entry(val parent: String?, val scope: String, val goal: String,
        val until: Long, val ready: Boolean, val requested: Boolean)
    private var entry: Entry? = null
    private val ready = MutableStateFlow(false)
    private val requested = MutableStateFlow(false)
    val taskReady = ready.asStateFlow()
    val dashboardRequested = requested.asStateFlow()

    @Synchronized
    fun enqueue(parent: String, scope: String, goal: String): Boolean {
        dropExpired()
        if (entry != null) return false // an old goal is never silently replaced
        set(Entry(parent, scope, goal, clock() + 600_000, false, false))
        return true
    }

    @Synchronized
    fun voice(scope: String, goal: String): Boolean {
        dropExpired()
        if (entry != null) return false
        set(Entry(null, scope, goal, clock() + 30_000, true, true))
        return true
    }

    @Synchronized
    fun settle(parent: String, scope: String, verified: Boolean) {
        dropExpired()
        val candidate = entry ?: return
        if (candidate.parent != parent) return
        if (!verified || candidate.scope != scope) set(null)
        else set(candidate.copy(ready = true, until = clock() + 300_000))
    }

    @Synchronized
    fun request(scope: String, explicit: Boolean): Boolean {
        dropExpired()
        val candidate = entry ?: return false
        if (candidate.scope != scope || !candidate.ready || candidate.requested) return false
        if (explicit || candidate.parent != null) {
            set(candidate.copy(requested = true))
            return true
        }
        return false
    }

    @Synchronized
    fun take(scope: String): String? {
        dropExpired()
        val candidate = entry ?: return null
        if (!candidate.ready || !candidate.requested) return null
        set(null)
        return candidate.goal.takeIf { candidate.scope == scope }
    }

    @Synchronized
    fun clear(parent: String? = null) {
        if (parent == null || entry?.parent == parent) set(null)
    }

    @Synchronized
    fun expire() = dropExpired()

    private fun dropExpired() {
        if (entry?.let { clock() >= it.until } == true) set(null)
    }

    private fun set(candidate: Entry?) {
        entry = candidate
        ready.value = candidate?.ready == true
        requested.value = candidate?.requested == true
    }
}
