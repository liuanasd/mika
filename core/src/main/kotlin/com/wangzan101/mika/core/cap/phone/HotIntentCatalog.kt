package com.wangzan101.mika.core.cap.phone

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 可热更新的本地 Intent 直达映射表（Hot-Reloadable Intent Catalog）：
 * 将常用系统功能与国内高频 App 目标页面映射为安全的 Intent / Deep Link，
 * 经 Aura 内置虚拟屏通道直接拉起目标页，省去 3~5 步冷启动与层级点按。
 *
 * 热更新机制：
 * - 优先读取沙箱外可热替换的 `files/intents/hot_intents.json`；
 * - 文件不存在或格式损坏时自动优雅回退到内置 `assets/intents/hot_intents.json`；
 * - 严格校验白名单 scheme 与包名，拒绝 `file://`、`content://` 及含非法控制字符的 URI。
 */
object HotIntentCatalog {

    @Serializable
    data class IntentShortcut(
        val id: String,
        val keywords: List<String>,
        val action: String = "android.intent.action.VIEW",
        val uri: String? = null,
        val packageName: String? = null,
        val description: String = "",
    )

    @Serializable
    data class CatalogFile(
        val version: Int = 1,
        val shortcuts: List<IntentShortcut> = emptyList(),
    )

    private val json = Json { ignoreUnknownKeys = true }

    private val ALLOWED_ACTIONS = setOf(
        "android.intent.action.VIEW",
        "android.settings.WIFI_SETTINGS",
        "android.settings.BLUETOOTH_SETTINGS",
        "android.settings.ACCESSIBILITY_SETTINGS",
        "android.settings.APPLICATION_DETAILS_SETTINGS",
        "android.settings.IGNORE_BATTERY_OPTIMIZATION_SETTINGS",
        "android.settings.SETTINGS",
        "android.intent.action.SHOW_ALARMS",
        "android.intent.action.SET_ALARM",
    )

    private val ALLOWED_SCHEMES = setOf(
        "https", "http", "weixin", "alipays", "taobao", "imeituan",
        "androidamap", "baidumap", "snssdk1128", "xhsdiscover", "openapp.jdmobile",
        "bilibili", "pinduoduo", "package",
    )

    private val PKG_REGEX = Regex("^[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+$")

    /** 加载热更新配置（优先外部覆盖文件，失败或不存在回退内置配置），并自动剔除不安全条目。 */
    fun load(overrideFile: File?, bundledJson: String): List<IntentShortcut> {
        val raw = overrideFile?.takeIf { it.isFile }?.let { f ->
            runCatching { f.readText(Charsets.UTF_8) }.getOrNull()
        }?.takeIf { it.isNotBlank() }
        val fromOverride = raw?.let(::parseSafely)
        val entries = if (!fromOverride.isNullOrEmpty()) fromOverride else parseSafely(bundledJson).orEmpty()
        return entries.filter(::isSafe)
    }

    private fun parseSafely(raw: String): List<IntentShortcut>? = runCatching {
        json.decodeFromString<CatalogFile>(raw).shortcuts
    }.getOrNull()

    fun isSafe(s: IntentShortcut): Boolean {
        if (s.id.isBlank() || s.keywords.isEmpty()) return false
        if (s.action !in ALLOWED_ACTIONS) return false
        if (s.packageName != null && !PKG_REGEX.matches(s.packageName)) return false
        val uri = s.uri
        if (uri != null) {
            if (uri.any { it.isISOControl() || it == '\n' || it == '\r' || it == ';' || it == '|' || it == '`' }) return false
            val scheme = uri.substringBefore(":", missingDelimiterValue = "").lowercase()
            if (scheme !in ALLOWED_SCHEMES) return false
        }
        return true
    }

    /** 按最长关键词优先匹配用户意图，返回可直接虚拟屏直达的 IntentShortcut。 */
    fun match(query: String, shortcuts: List<IntentShortcut>): IntentShortcut? {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return null
        var best: Pair<IntentShortcut, Int>? = null
        for (item in shortcuts) {
            if (!isSafe(item)) continue
            for (kw in item.keywords) {
                val k = kw.trim().lowercase()
                if (k.length >= 2 && k in q) {
                    if (best == null || k.length > best.second) {
                        best = item to k.length
                    }
                }
            }
        }
        return best?.first
    }
}
