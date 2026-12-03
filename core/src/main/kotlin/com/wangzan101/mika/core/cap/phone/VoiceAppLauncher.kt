package com.wangzan101.mika.core.cap.phone

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 自定义语音启动软件规则引擎（0 大模型、0 网络延迟本地直达）：
 * 配合手机端 C++ 原生 `sherpa-onnx` 离线语音识别或悬浮胶囊语音输入，
 * 在 <300ms 内将自定义语音触发词或“打开/启动 + 应用名”直接映射为目标 App 包名或 Intent 直达页。
 *
 * 匹配优先级：
 * 1. 用户自定义语音启动规则（支持多别名、最长词优先，如“启动老板” -> `com.hpbr.bosszhipin`）；
 * 2. 通用动态短语“打开/启动/进入 + 已安装 App 名称”（无需手动配置即可秒开本机任意软件）；
 * 3. `HotIntentCatalog` 热更新直达快捷方式（如“支付宝扫码”、“打开WiFi设置”）；
 * 4. 仅当全部未命中（例如复杂多步任务“帮我在美团点一杯咖啡”）时返回 null，交由 Aura 大模型接管。
 */
object VoiceAppLauncher {

    @Serializable
    data class VoiceCommandRule(
        val id: String,
        val triggers: List<String>,
        val targetPackage: String? = null,
        val shortcutId: String? = null,
        val appLabel: String = "",
        val enabled: Boolean = true,
    )

    @Serializable
    data class RulesFile(
        val version: Int = 1,
        val wakePrefix: String = "小极光",
        val rules: List<VoiceCommandRule> = emptyList(),
    )

    sealed interface MatchResult {
        data class LaunchApp(val packageName: String, val label: String, val matchedBy: String) : MatchResult
        data class LaunchShortcut(val shortcut: HotIntentCatalog.IntentShortcut, val matchedBy: String) : MatchResult
        data class WakeAura(val commandAfterWake: String) : MatchResult
    }

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
    private val PUNCT_REGEX = Regex("[\\p{Punct}\\s，。！？、；：“”‘’（）【】《》]+")
    private val LAUNCH_VERBS = listOf("帮我打开", "请打开", "打开", "启动", "运行", "进入", "开启", "open ", "launch ")
    private val COMPLEX_TASK_CUES = listOf("并且", "然后", "搜索", "查一下", "发消息", "发给", "回复", "投递", "点一杯", "买", "下单", "看看", "找一下")

    fun defaultRules(): List<VoiceCommandRule> = listOf(
        VoiceCommandRule("wx", listOf("打开微信", "启动微信"), targetPackage = "com.tencent.mm", appLabel = "微信"),
        VoiceCommandRule("alipay", listOf("打开支付宝", "启动支付宝"), targetPackage = "com.eg.android.AlipayGphone", appLabel = "支付宝"),
        VoiceCommandRule("boss", listOf("打开老板直聘", "打开boss直聘", "打开波斯直聘", "启动boss"), targetPackage = "com.hpbr.bosszhipin", appLabel = "BOSS直聘"),
        VoiceCommandRule("taobao", listOf("打开淘宝", "启动淘宝"), targetPackage = "com.taobao.taobao", appLabel = "淘宝"),
        VoiceCommandRule("meituan", listOf("打开美团", "启动美团"), targetPackage = "com.sankuai.meituan", appLabel = "美团"),
        VoiceCommandRule("douyin", listOf("打开抖音", "启动抖音"), targetPackage = "com.ss.android.ugc.aweme", appLabel = "抖音"),
        VoiceCommandRule("xhs", listOf("打开小红书", "启动小红书"), targetPackage = "com.xingin.xhs", appLabel = "小红书"),
        VoiceCommandRule("amap", listOf("打开高德", "打开高德地图"), targetPackage = "com.autonavi.minimap", appLabel = "高德地图"),
        VoiceCommandRule("bili", listOf("打开b站", "打开哔哩哔哩", "打开比站"), targetPackage = "tv.danmaku.bili", appLabel = "哔哩哔哩"),
    )

    fun encodeRules(file: RulesFile): String = json.encodeToString(RulesFile.serializer(), file)

    fun decodeRules(raw: String): RulesFile? = runCatching {
        json.decodeFromString(RulesFile.serializer(), raw)
    }.getOrNull()

    internal fun normalize(text: String): String =
        PUNCT_REGEX.replace(text.trim().lowercase(), "")

    /**
     * 尝试本地匹配自定义语音启动指令；若属于多步复杂任务（如“打开美团帮我点外卖”）返回 null 交由大模型处理。
     */
    fun match(
        spokenText: String,
        rules: List<VoiceCommandRule>,
        installedApps: List<Pair<String, String>> = emptyList(),
        shortcuts: List<HotIntentCatalog.IntentShortcut> = emptyList(),
        wakePrefixes: List<String> = listOf("小极光", "极光", "aura", "奥拉"),
        requireWakePrefix: Boolean = false,
    ): MatchResult? {
        val rawNorm = normalize(spokenText)
        if (rawNorm.length < 2) return null

        var body = rawNorm
        var woke = false
        for (p in wakePrefixes.map(::normalize).filter { it.length >= 2 }.sortedByDescending { it.length }) {
            if (body.startsWith(p)) {
                body = body.removePrefix(p)
                woke = true
                break
            }
        }
        if (requireWakePrefix && !woke) return null
        if (body.isEmpty()) {
            return if (woke) MatchResult.WakeAura("") else null
        }

        // 含复杂多步任务词（如“打开微信帮我发消息给张三”）时，不截胡直接交给大模型（若带唤醒词则返回 WakeAura）
        val isComplex = COMPLEX_TASK_CUES.any { cue ->
            val nc = normalize(cue)
            nc.isNotEmpty() && nc in body && body.length > nc.length + 4
        }
        if (isComplex) {
            return if (woke) MatchResult.WakeAura(spokenText.trim()) else null
        }

        // 1. 优先匹配自定义规则（最长触发词优先）
        var bestRule: Pair<VoiceCommandRule, Int>? = null
        for (rule in rules) {
            if (!rule.enabled) continue
            for (trigger in rule.triggers) {
                val nt = normalize(trigger)
                if (nt.length < 2) continue
                if (body == nt || (nt in body && body.length <= nt.length + 3)) {
                    if (bestRule == null || nt.length > bestRule.second) {
                        bestRule = rule to nt.length
                    }
                }
            }
        }
        bestRule?.first?.let { r ->
            if (!r.shortcutId.isNullOrBlank()) {
                shortcuts.firstOrNull { it.id == r.shortcutId }?.let { sc ->
                    return MatchResult.LaunchShortcut(sc, "custom_rule:${r.id}")
                }
            }
            if (!r.targetPackage.isNullOrBlank()) {
                return MatchResult.LaunchApp(r.targetPackage, r.appLabel.ifBlank { r.targetPackage }, "custom_rule:${r.id}")
            }
        }

        // 2. 匹配热更新 Intent 快捷方式（如“支付宝扫码”、“打开WiFi设置”）
        HotIntentCatalog.match(body, shortcuts)?.let { sc ->
            return MatchResult.LaunchShortcut(sc, "hot_intent:${sc.id}")
        }

        // 3. 匹配通用短语「打开/启动/进入 + 本机已安装 App 名称」
        val strippedAppQuery = LAUNCH_VERBS.map(::normalize)
            .firstOrNull { v -> body.startsWith(v) && body.length > v.length }
            ?.let { body.removePrefix(it) }
        if (!strippedAppQuery.isNullOrBlank() && installedApps.isNotEmpty()) {
            var bestApp: Pair<Pair<String, String>, Int>? = null
            for ((pkg, label) in installedApps) {
                val nl = normalize(label)
                if (nl.length < 2) continue
                if (strippedAppQuery == nl || (nl in strippedAppQuery && strippedAppQuery.length <= nl.length + 2) ||
                    (strippedAppQuery.length >= 2 && strippedAppQuery in nl && nl.length <= strippedAppQuery.length + 3)
                ) {
                    val score = if (strippedAppQuery == nl) 1000 + nl.length else nl.length
                    if (bestApp == null || score > bestApp.second) {
                        bestApp = (pkg to label) to score
                    }
                }
            }
            bestApp?.first?.let { (pkg, label) ->
                return MatchResult.LaunchApp(pkg, label, "installed_app")
            }
        }

        return if (woke) MatchResult.WakeAura(spokenText.trim()) else null
    }
}
