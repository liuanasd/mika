package com.wangzan101.mika.voice.launcher

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.wangzan101.mika.cap.phone.AndroidHotIntentLoader
import com.wangzan101.mika.cap.phone.a11y.launchableApps
import com.wangzan101.mika.core.cap.phone.VoiceAppLauncher
import java.io.File

/**
 * Android 端自定义语音启动软件管理器：
 * - 持久化自定义语音触发规则至 `files/voice_launcher_rules.json`；
 * - 命中自定义词、已安装 App 名称或热更新 Intent 时，<150ms 离线直接拉起目标软件（不经过大模型）。
 */
class AndroidVoiceAppLauncher(context: Context) {
    private val appContext = context.applicationContext
    private val rulesFile = File(appContext.filesDir, RULES_FILE)
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val hotIntents = AndroidHotIntentLoader(appContext)

    data class LaunchOutcome(
        val label: String,
        val matchedBy: String,
        val launched: Boolean,
    )

    fun wakeEnabled(): Boolean = prefs.getBoolean(KEY_WAKE_ENABLED, false)

    fun setWakeEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_WAKE_ENABLED, enabled).apply()
    }

    fun wakePrefix(): String = prefs.getString(KEY_WAKE_PREFIX, DEFAULT_WAKE_PREFIX)
        ?.trim().orEmpty().ifEmpty { DEFAULT_WAKE_PREFIX }

    fun setWakePrefix(prefix: String) {
        val clean = prefix.trim().ifEmpty { DEFAULT_WAKE_PREFIX }
        prefs.edit().putString(KEY_WAKE_PREFIX, clean).apply()
    }

    fun loadRules(): List<VoiceAppLauncher.VoiceCommandRule> {
        val saved = rulesFile.takeIf { it.isFile }?.let { f ->
            runCatching { VoiceAppLauncher.decodeRules(f.readText(Charsets.UTF_8)) }.getOrNull()
        }
        return saved?.rules?.takeIf { it.isNotEmpty() } ?: VoiceAppLauncher.defaultRules()
    }

    fun saveRules(rules: List<VoiceAppLauncher.VoiceCommandRule>) {
        runCatching {
            val payload = VoiceAppLauncher.encodeRules(
                VoiceAppLauncher.RulesFile(version = 1, wakePrefix = wakePrefix(), rules = rules),
            )
            rulesFile.writeText(payload, Charsets.UTF_8)
        }
    }

    fun addOrUpdateRule(trigger: String, packageName: String, appLabel: String) {
        val cleanTrigger = trigger.trim()
        if (cleanTrigger.isEmpty() || packageName.isBlank()) return
        val existing = loadRules().toMutableList()
        val id = "custom_${packageName.replace('.', '_')}_${cleanTrigger.hashCode().toUInt()}"
        val idx = existing.indexOfFirst { it.targetPackage == packageName }
        if (idx >= 0) {
            val prev = existing[idx]
            existing[idx] = prev.copy(
                triggers = (prev.triggers + cleanTrigger).distinct(),
                appLabel = appLabel.ifBlank { prev.appLabel },
                enabled = true,
            )
        } else {
            existing.add(
                0,
                VoiceAppLauncher.VoiceCommandRule(
                    id = id,
                    triggers = listOf(cleanTrigger),
                    targetPackage = packageName,
                    appLabel = appLabel.ifBlank { packageName },
                    enabled = true,
                ),
            )
        }
        saveRules(existing)
    }

    fun removeRule(id: String) {
        saveRules(loadRules().filterNot { it.id == id })
    }

    /** 尝试本地零延迟语音启动软件或直达页；未命中返回 null（调用方照常交给大模型）。 */
    fun tryLaunch(spokenText: String, requireWakePrefix: Boolean = false): LaunchOutcome? {
        val installed = runCatching { launchableApps(appContext.packageManager, appContext.packageName) }.getOrDefault(emptyList())
        val prefixes = listOf(wakePrefix(), "小极光", "极光", "aura", "奥拉").distinct()
        val matched = VoiceAppLauncher.match(
            spokenText = spokenText,
            rules = loadRules(),
            installedApps = installed,
            shortcuts = hotIntents.shortcuts(),
            wakePrefixes = prefixes,
            requireWakePrefix = requireWakePrefix,
        ) ?: return null

        return when (matched) {
            is VoiceAppLauncher.MatchResult.LaunchApp -> {
                val ok = launchPackage(matched.packageName)
                LaunchOutcome(matched.label, matched.matchedBy, ok)
            }
            is VoiceAppLauncher.MatchResult.LaunchShortcut -> {
                val sc = matched.shortcut
                val intent = Intent(sc.action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).apply {
                    if (!sc.uri.isNullOrBlank()) data = Uri.parse(sc.uri)
                    if (!sc.packageName.isNullOrBlank()) `package` = sc.packageName
                }
                val ok = runCatching { appContext.startActivity(intent); true }.getOrDefault(false)
                LaunchOutcome(sc.description.ifBlank { sc.id }, matched.matchedBy, ok)
            }
            is VoiceAppLauncher.MatchResult.WakeAura -> {
                val ok = launchPackage(appContext.packageName)
                LaunchOutcome("Aura", "wake_word", ok)
            }
        }
    }

    private fun launchPackage(packageName: String): Boolean = runCatching {
        val intent = appContext.packageManager.getLaunchIntentForPackage(packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            ?: return false
        appContext.startActivity(intent)
        true
    }.getOrDefault(false)

    companion object {
        private const val PREFS = "aura_voice_launcher"
        private const val KEY_WAKE_ENABLED = "wake_enabled"
        private const val KEY_WAKE_PREFIX = "wake_prefix"
        private const val DEFAULT_WAKE_PREFIX = "小极光"
        private const val RULES_FILE = "voice_launcher_rules.json"
    }
}
