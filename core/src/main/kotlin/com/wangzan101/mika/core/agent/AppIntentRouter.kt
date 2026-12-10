package com.wangzan101.mika.core.agent

import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 通用配置驱动的 Intent 直达路由器（`app_intents.json`）：
 * - 仅内置标准 Android 系统页与通用 Intent 模板，严禁硬编码任何特定第三方业务 App；
 * - 支持沙箱外热更新覆盖（`files/intents/app_intents.json`），缺失或损坏时回退内置资产；
 * - 命中配置时 1 步 Intent 直达目标页；拉起失败自动降级回 `phone_launch_app` + 控件树导航。
 */
object AppIntentRouter {

    @Serializable
    data class Route(
        val id: String,
        val keywords: List<String>,
        val action: String? = null,
        val uriTemplate: String? = null,
        val packageName: String? = null,
        val fallbackPackage: String? = null,
        val description: String = "",
    )

    @Serializable
    data class ConfigFile(
        val version: Int = 1,
        val routes: List<Route> = emptyList(),
    )

    interface DirectIntentPort {
        suspend fun openIntent(action: String?, uri: String?, packageName: String?): Boolean
        suspend fun launchPackage(packageName: String): Boolean
    }

    sealed interface DirectOutcome {
        data object NotMatched : DirectOutcome
        data class DirectOpened(val route: Route, val resolvedUri: String?) : DirectOutcome
        data class FallbackLaunched(val route: Route, val fallbackPackage: String) : DirectOutcome
        data class Failed(val route: Route, val reason: String) : DirectOutcome
    }

    private val json = Json { ignoreUnknownKeys = true }

    val ALLOWED_ACTIONS: Set<String> = setOf(
        "android.settings.SETTINGS",
        "android.settings.WIFI_SETTINGS",
        "android.settings.BLUETOOTH_SETTINGS",
        "android.settings.DISPLAY_SETTINGS",
        "android.settings.SOUND_SETTINGS",
        "android.settings.BATTERY_SAVER_SETTINGS",
        "android.settings.APPLICATION_DETAILS_SETTINGS",
        "android.settings.APPLICATION_SETTINGS",
        "android.settings.DATE_SETTINGS",
        "android.settings.LOCALE_SETTINGS",
        "android.settings.DEVICE_INFO_SETTINGS",
        "android.settings.LOCATION_SOURCE_SETTINGS",
        "android.settings.INTERNAL_STORAGE_SETTINGS",
        "android.settings.ACCESSIBILITY_SETTINGS",
        "android.intent.action.VIEW",
        "android.intent.action.DIAL",
        "android.intent.action.SHOW_ALARMS",
        "android.intent.action.SET_ALARM",
    )

    val ALLOWED_SCHEMES: Set<String> = setOf(
        "https", "http", "package", "tel", "mailto", "geo", "sms",
    )

    private val PKG_REGEX = Regex("^[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+$")
    private val PLACEHOLDER_REGEX = Regex("\\{([a-zA-Z0-9_]+)\\}")
    private val PACKAGE_EXTRACT_REGEX = Regex("\\b([a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+){2,})\\b")
    private val PHONE_EXTRACT_REGEX = Regex("\\b(\\+?[0-9][0-9\\-]{5,18}[0-9])\\b")
    private val HOST_EXTRACT_REGEX = Regex("(?:https?://)?([a-zA-Z0-9-]+(?:\\.[a-zA-Z0-9-]+)+(?:/[^\\s]*)?)")

    fun load(overrideFile: File?, bundledJson: String): List<Route> {
        val rawOverride = overrideFile?.takeIf { it.isFile }?.let { f ->
            runCatching { f.readText(Charsets.UTF_8) }.getOrNull()
        }?.takeIf { it.isNotBlank() }
        val fromOverride = rawOverride?.let(::parseSafely)
        val rawRoutes = if (!fromOverride.isNullOrEmpty()) fromOverride else parseSafely(bundledJson).orEmpty()
        return rawRoutes.filter(::isSafe)
    }

    private fun parseSafely(raw: String): List<Route>? = runCatching {
        json.decodeFromString<ConfigFile>(raw).routes
    }.getOrNull()

    fun isSafe(route: Route): Boolean {
        if (route.id.isBlank() || route.keywords.isEmpty()) return false
        if (route.action == null && route.uriTemplate == null) return false
        if (route.action != null && route.action !in ALLOWED_ACTIONS) return false
        if (route.packageName != null && !PKG_REGEX.matches(route.packageName)) return false
        if (route.fallbackPackage != null && !PKG_REGEX.matches(route.fallbackPackage)) return false
        val tmpl = route.uriTemplate
        if (tmpl != null) {
            if (tmpl.length > 512) return false
            if (tmpl.any { it.isISOControl() || it == ';' || it == '|' || it == '`' || it == '$' }) return false
            val scheme = tmpl.substringBefore(":", missingDelimiterValue = "").lowercase()
            if (scheme !in ALLOWED_SCHEMES) return false
        }
        return true
    }

    /** 按最长关键词匹配用户目标，并解析可选 URI 模板占位符（缺失占位符值则跳过该模板）。 */
    fun match(goal: String, routes: List<Route>): Pair<Route, String?>? {
        val normalized = goal.trim().lowercase()
        if (normalized.isEmpty()) return null
        var best: Triple<Route, String?, Int>? = null
        for (route in routes) {
            if (!isSafe(route)) continue
            val resolvedUri = resolveTemplate(route.uriTemplate, goal) ?: continue
            val cleanUri = resolvedUri.ifEmpty { null }
            for (kw in route.keywords) {
                val k = kw.trim().lowercase()
                if (k.length >= 2 && k in normalized) {
                    if (best == null || k.length > best.third) {
                        best = Triple(route, cleanUri, k.length)
                    }
                }
            }
        }
        return best?.let { it.first to it.second }
    }

    internal fun resolveTemplate(template: String?, goal: String): String? {
        if (template == null) return ""
        if (!PLACEHOLDER_REGEX.containsMatchIn(template)) return template
        var missing = false
        val expanded = PLACEHOLDER_REGEX.replace(template) { m ->
            val key = m.groupValues[1].lowercase()
            val value = when (key) {
                "package" -> PACKAGE_EXTRACT_REGEX.find(goal)?.groupValues?.get(1)
                "number", "phone" -> PHONE_EXTRACT_REGEX.find(goal)?.groupValues?.get(1)?.replace("-", "")
                "host", "url" -> HOST_EXTRACT_REGEX.find(goal)?.groupValues?.get(1)?.removePrefix("https://")?.removePrefix("http://")
                else -> null
            }
            if (value.isNullOrBlank() || value.any { it.isWhitespace() || it.isISOControl() || it == ';' || it == '|' || it == '`' }) {
                missing = true
                ""
            } else {
                value
            }
        }
        if (missing) return null
        return expanded
    }

    suspend fun tryDirectLaunch(
        goal: String,
        routes: List<Route>,
        port: DirectIntentPort,
    ): DirectOutcome {
        val (route, resolvedUri) = match(goal, routes) ?: return DirectOutcome.NotMatched
        val directOk = runCatching {
            port.openIntent(route.action, resolvedUri, route.packageName)
        }.getOrDefault(false)
        if (directOk) {
            return DirectOutcome.DirectOpened(route, resolvedUri)
        }
        val fb = route.fallbackPackage ?: route.packageName
        if (!fb.isNullOrBlank()) {
            val fallbackOk = runCatching { port.launchPackage(fb) }.getOrDefault(false)
            if (fallbackOk) {
                return DirectOutcome.FallbackLaunched(route, fb)
            }
        }
        return DirectOutcome.Failed(route, "direct_intent_and_fallback_failed")
    }
}
