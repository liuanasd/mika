package com.wangzan101.mika.cloud

import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A preference per authenticated device, separate from signed historical grants.
 * OFF is a durable local veto. A fresh GET cannot undo it; only an explicit ON
 * followed by a matching authenticated acknowledgement can retire the veto.
 */
internal class DeviceExperience(private val prefs: SharedPreferences) {
    class Setting(
        val scope: String,
        val enabled: Boolean,
        val supported: Boolean,
        val pending: Boolean,
        val saved: Boolean = true,
        // ON selected while OFF is still pending must send OFF first, even after restart.
        val postEnabled: Boolean = enabled,
    ) {
        val active get() = enabled && supported && !pending && saved
    }

    private val mutable = MutableStateFlow<Setting?>(null)
    val state = mutable.asStateFlow()

    @Synchronized fun unbind() { mutable.value = null }

    /** Ignore a GET that raced a choice or a policy write in this same session. */
    @Synchronized fun bind(scope: String?, remote: Boolean?, beforeRead: Setting?) {
        if (scope == null) return unbind()
        val current = mutable.value
        if (current != null && current.scope == scope && (current !== beforeRead || !current.saved)) return
        val local = try { prefs.getString(scope, null) } catch (_: Exception) { OFF }
        val enabled = when (local) {
            null -> remote ?: true
            PENDING_ON, OFF_THEN_ON -> true
            else -> false
        }
        val supported = remote != null
        val pending = local == PENDING_ON || local == PENDING_OFF || local == OFF_THEN_ON ||
            !enabled && remote == true
        val postEnabled = enabled && local != OFF_THEN_ON
        if (current?.scope == scope && current.enabled == enabled && current.supported == supported &&
            current.pending == pending && current.postEnabled == postEnabled) return
        mutable.value = Setting(scope, enabled, supported, pending, postEnabled = postEnabled)
    }

    @Synchronized fun choose(scope: String, enabled: Boolean) {
        val current = mutable.value?.takeIf { it.scope == scope } ?: return
        if (current.enabled == enabled && current.saved) return
        // Fence the live engine before any I/O. Never publish an ON request to
        // the writer before the user's explicit choice is durably recorded.
        val choice = when {
            !enabled -> PENDING_OFF
            current.pending || !current.saved -> OFF_THEN_ON
            else -> PENDING_ON
        }
        val next = Setting(scope, enabled, current.supported, pending = true, postEnabled = choice == PENDING_ON)
        if (!enabled) mutable.value = next
        if (save(scope, choice)) {
            mutable.value = next
        } else {
            mutable.value = Setting(scope, false, current.supported, pending = true, saved = false)
        }
    }

    private fun save(scope: String, choice: String?) = try {
        prefs.edit().putString(scope, choice).commit()
    } catch (_: Exception) { false }

    @Synchronized private fun acknowledge(sent: Setting) {
        if (mutable.value !== sent) return
        // An OFF barrier closes the old server epoch, including when the user
        // selected ON before we could send OFF. Do not coalesce those writes.
        val enableNext = sent.enabled && !sent.postEnabled
        val saved = save(sent.scope, when {
            enableNext -> PENDING_ON
            sent.enabled -> null
            else -> OFF
        })
        mutable.value = Setting(sent.scope, sent.enabled && saved, sent.supported,
            pending = enableNext && saved, saved = saved)
    }

    /** One bounded authenticated writer; a new choice supersedes pending retry, not an in-flight POST. */
    suspend fun synchronize(post: suspend (Setting) -> Unit) {
        state.collect { sent ->
            if (sent == null || !sent.pending || !sent.supported || sent.enabled && !sent.saved) return@collect
            var backoff = 2_000L
            while (mutable.value === sent) {
                try {
                    post(sent)
                    acknowledge(sent)
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    withTimeoutOrNull(backoff) { state.first { it !== sent } }
                    backoff = (backoff * 2).coerceAtMost(60_000L)
                }
            }
        }
    }

    private companion object {
        const val PENDING_OFF = "pending_off"
        const val PENDING_ON = "pending_on"
        const val OFF_THEN_ON = "off_then_on"
        const val OFF = "off"
    }
}
