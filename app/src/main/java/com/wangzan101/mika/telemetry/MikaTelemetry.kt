package com.wangzan101.mika.telemetry

import android.content.Context
import android.util.Base64
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.run.record.RunMetrics
import com.wangzan101.mika.core.run.record.RunSink
import com.wangzan101.mika.core.telemetry.TelemetryClient
import com.wangzan101.mika.core.telemetry.TelemetryDiskQueue
import com.wangzan101.mika.core.telemetry.TelemetryEvent
import com.wangzan101.mika.settings.KeystoreKeyCipher
import kotlinx.coroutines.CoroutineScope
import java.io.File

/**
 * Encrypted local config for self-hosted monitoring.
 * Uses a dedicated monitoring API key isolated from any LiteLLM gateway key;
 * no credentials are ever hardcoded in source or logged.
 */
class MonitorSettings(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val cipher by lazy { KeystoreKeyCipher("mika-monitor-key") }

    fun endpointUrl(): String? = prefs.getString(KEY_ENDPOINT, null)?.trim()?.ifEmpty { null }

    fun setEndpointUrl(url: String?) {
        prefs.edit().putString(KEY_ENDPOINT, url?.trim().orEmpty()).apply()
    }

    fun enabled(): Boolean = prefs.getBoolean(KEY_ENABLED, false) && endpointUrl() != null && apiKey() != null

    fun setEnabled(on: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, on).apply()
    }

    fun apiKey(): String? {
        val stored = prefs.getString(KEY_API_KEY_ENC, null) ?: return null
        return runCatching {
            String(cipher.decrypt(Base64.decode(stored, Base64.NO_WRAP)), Charsets.UTF_8)
        }.getOrNull()?.trim()?.ifEmpty { null }
    }

    fun setApiKey(key: String?) {
        if (key.isNullOrBlank()) {
            prefs.edit().remove(KEY_API_KEY_ENC).apply()
            return
        }
        val enc = Base64.encodeToString(cipher.encrypt(key.trim().toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        prefs.edit().putString(KEY_API_KEY_ENC, enc).apply()
    }

    companion object {
        private const val PREFS = "mika_monitor_settings"
        private const val KEY_ENDPOINT = "endpoint_url"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_API_KEY_ENC = "api_key_enc"
    }
}

/** Process-wide telemetry bridge subscribing to [RunEvent] streams and forwarding safe [RunMetrics] snapshots. */
class MikaTelemetry(
    context: Context,
    scope: CoroutineScope,
    activeTasksProvider: () -> Int = { 0 },
    activeDisplaysProvider: () -> Int = { 0 },
) {
    val settings = MonitorSettings(context)
    val audit = RuntimeAuditMonitor(context, scope, activeTasksProvider, activeDisplaysProvider)
    val queue = TelemetryDiskQueue(File(context.applicationContext.filesDir, TelemetryDiskQueue.FILE_NAME))
    val client = TelemetryClient(
        baseUrlProvider = { if (settings.enabled()) settings.endpointUrl() else null },
        apiKeyProvider = { if (settings.enabled()) settings.apiKey() else null },
        queue = queue,
        scope = scope,
    )

    /** Returns a [RunSink] attached to a single run's [RunEventBus] that emits real-time safe telemetry. */
    fun sinkFor(
        runId: String,
        currentAppProvider: () -> String? = { null },
        currentSiteProvider: () -> String? = { null },
        selfHealCountProvider: () -> Int = { 0 },
        shizukuReconnectsProvider: () -> Int = { 0 },
    ): RunSink = object : RunSink {
        private val builder = RunMetrics.Builder(runId)

        override fun event(e: RunEvent) {
            builder.add(e)
            audit.recordRunEvent(runId, e, currentAppProvider())
            if (!settings.enabled()) return
            when (e) {
                is RunEvent.TaskStarted -> {
                    client.onRunStarted(runId, e.goal, currentAppProvider())
                }
                is RunEvent.ModelReply -> {
                    val m = builder.build() ?: return
                    client.onStepProgress(
                        TelemetryEvent.fromMetrics(
                            metrics = m,
                            seq = 0,
                            eventType = TelemetryEvent.TYPE_STEP,
                            tsMs = e.atMs,
                            appPackage = currentAppProvider(),
                            siteUrlOrDomain = currentSiteProvider(),
                            selfHealCount = selfHealCountProvider(),
                            shizukuReconnects = shizukuReconnectsProvider(),
                        ),
                    )
                }
                is RunEvent.State -> {
                    if (e.name in setOf("screen_switch", "self_heal", "shizuku_reconnect", "model_switch")) {
                        val m = builder.build() ?: return
                        client.onStepProgress(
                            TelemetryEvent.fromMetrics(
                                metrics = m,
                                seq = 0,
                                eventType = if (e.name == "screen_switch") TelemetryEvent.TYPE_SCREEN_SWITCH else TelemetryEvent.TYPE_SELF_HEAL,
                                tsMs = e.atMs,
                                appPackage = currentAppProvider(),
                                siteUrlOrDomain = currentSiteProvider(),
                                screenSwitchState = e.name,
                                selfHealCount = selfHealCountProvider(),
                                shizukuReconnects = shizukuReconnectsProvider(),
                            ),
                            forceImmediate = true,
                        )
                    }
                }
                is RunEvent.TaskEnded -> {
                    val m = builder.build() ?: return
                    client.onRunFinished(
                        TelemetryEvent.fromMetrics(
                            metrics = m,
                            seq = 0,
                            eventType = TelemetryEvent.TYPE_FINISH,
                            tsMs = e.atMs,
                            appPackage = currentAppProvider(),
                            siteUrlOrDomain = currentSiteProvider(),
                            selfHealCount = selfHealCountProvider(),
                            shizukuReconnects = shizukuReconnectsProvider(),
                            errorKind = e.kind,
                        ),
                    )
                }
                else -> Unit
            }
        }
    }

    fun reportRollback(slot: String, reason: String) {
        if (!settings.enabled()) return
        client.reportAnomaly(
            TelemetryEvent(
                runId = "hot-update",
                seq = 1,
                eventType = TelemetryEvent.TYPE_ROLLBACK,
                tsMs = System.currentTimeMillis(),
                goal = "rollback:$slot",
                errorKind = reason,
            ),
        )
    }
}
