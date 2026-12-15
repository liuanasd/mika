package com.wangzan101.mika.cloud

import android.content.Context
import android.content.SharedPreferences

/**
 * Lightweight local CN/EN/abbreviation alias cache for fast zero-latency App matching.
 * Paired with Relay's 3-tier funnel (seed -> SQLite control_app_aliases -> LLM semantic match):
 * any alias matched by Relay and confirmed by successful launch is cached locally here too.
 */
internal object AppAliasCache {
    private const val PREFS_NAME = "mika-app-alias-cache-v1"
    private const val MAX_DYNAMIC_ENTRIES = 120

    private val builtInAliases: Map<String, List<String>> = mapOf(
        "wechat" to listOf("com.tencent.mm"),
        "wx" to listOf("com.tencent.mm"),
        "微信" to listOf("com.tencent.mm"),
        "xhs" to listOf("com.xingin.xhs"),
        "xiaohongshu" to listOf("com.xingin.xhs"),
        "rednote" to listOf("com.xingin.xhs"),
        "小红书" to listOf("com.xingin.xhs"),
        "b站" to listOf("tv.danmaku.bili"),
        "bilibili" to listOf("tv.danmaku.bili"),
        "哔哩哔哩" to listOf("tv.danmaku.bili"),
        "amap" to listOf("com.autonavi.minimap"),
        "gaode" to listOf("com.autonavi.minimap"),
        "高德" to listOf("com.autonavi.minimap"),
        "高德地图" to listOf("com.autonavi.minimap"),
        "boss" to listOf("com.hpbr.bosszhipin"),
        "boss直聘" to listOf("com.hpbr.bosszhipin"),
        "直聘" to listOf("com.hpbr.bosszhipin"),
        "douyin" to listOf("com.ss.android.ugc.aweme"),
        "tiktok" to listOf("com.ss.android.ugc.aweme", "com.zhiliaoapp.musically"),
        "抖音" to listOf("com.ss.android.ugc.aweme"),
        "taobao" to listOf("com.taobao.taobao"),
        "tb" to listOf("com.taobao.taobao"),
        "淘宝" to listOf("com.taobao.taobao"),
        "jd" to listOf("com.jingdong.app.mall"),
        "jingdong" to listOf("com.jingdong.app.mall"),
        "京东" to listOf("com.jingdong.app.mall"),
        "pdd" to listOf("com.xunmeng.pinduoduo"),
        "拼多多" to listOf("com.xunmeng.pinduoduo"),
        "meituan" to listOf("com.sankuai.meituan"),
        "美团" to listOf("com.sankuai.meituan"),
        "eleme" to listOf("me.ele"),
        "饿了么" to listOf("me.ele"),
        "feishu" to listOf("com.ss.android.lark"),
        "lark" to listOf("com.ss.android.lark"),
        "飞书" to listOf("com.ss.android.lark"),
        "dingtalk" to listOf("com.alibaba.android.rimet"),
        "钉钉" to listOf("com.alibaba.android.rimet"),
        "qq" to listOf("com.tencent.mobileqq"),
        "zhihu" to listOf("com.zhihu.android"),
        "知乎" to listOf("com.zhihu.android"),
        "weibo" to listOf("com.sina.weibo"),
        "微博" to listOf("com.sina.weibo"),
        "didi" to listOf("com.sdu.didi.psnger"),
        "滴滴" to listOf("com.sdu.didi.psnger"),
        "ctrip" to listOf("ctrip.android.view"),
        "trip" to listOf("ctrip.android.view"),
        "携程" to listOf("ctrip.android.view"),
        "netease" to listOf("com.netease.cloudmusic"),
        "网易云" to listOf("com.netease.cloudmusic"),
        "qqmusic" to listOf("com.tencent.qqmusic"),
        "qq音乐" to listOf("com.tencent.qqmusic"),
        "kugou" to listOf("com.kugou.android"),
        "酷狗" to listOf("com.kugou.android"),
        "baidu" to listOf("com.baidu.searchbox"),
        "百度" to listOf("com.baidu.searchbox"),
        "baidumap" to listOf("com.baidu.BaiduMap"),
        "百度地图" to listOf("com.baidu.BaiduMap"),
        "xianyu" to listOf("com.taobao.idlefish"),
        "闲鱼" to listOf("com.taobao.idlefish"),
        "quark" to listOf("com.quark.browser"),
        "夸克" to listOf("com.quark.browser"),
        "capcut" to listOf("com.lemon.lv", "com.lemon.lvoverseas"),
        "剪映" to listOf("com.lemon.lv"),
        "settings" to listOf("com.android.settings"),
        "系统设置" to listOf("com.android.settings"),
        "设置" to listOf("com.android.settings"),
        "chrome" to listOf("com.android.chrome"),
        "camera" to listOf("com.android.camera", "com.vivo.camera"),
        "相机" to listOf("com.android.camera", "com.vivo.camera"),
        "notes" to listOf("com.vivo.notes", "com.miui.notes"),
        "便签" to listOf("com.vivo.notes", "com.miui.notes"),
        "备忘录" to listOf("com.vivo.notes", "com.miui.notes"),
        "clock" to listOf("com.android.deskclock", "com.vivo.clock"),
        "闹钟" to listOf("com.android.deskclock", "com.vivo.clock"),
        "calendar" to listOf("com.bbk.calendar", "com.android.calendar"),
        "日历" to listOf("com.bbk.calendar", "com.android.calendar"),
    )

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * Match installed launcher apps against built-in CN/EN/abbreviation aliases
     * and locally learned aliases. Never matches outside [available].
     */
    fun match(context: Context?, goal: String, available: List<Pair<String, String>>): List<Pair<String, String>> {
        if (goal.isBlank() || available.isEmpty()) return emptyList()
        val byPkg = available.associateBy { it.first }
        val folded = PlanApplications.folded(goal)
        val asciiTokens = goal.lowercase(java.util.Locale.ROOT)
            .split(Regex("[^a-z0-9]+")).filter { it.length >= 2 }.toSet()
        val hits = linkedMapOf<String, Pair<String, String>>()

        fun checkAlias(alias: String, pkgs: List<String>) {
            val isAscii = alias.all { it in 'a'..'z' || it in '0'..'9' }
            val matched = if (isAscii) alias in asciiTokens else folded.contains(alias)
            if (!matched) return
            for (pkg in pkgs) {
                val app = byPkg[pkg] ?: continue
                hits.putIfAbsent(pkg, app)
            }
        }

        // 1. Dynamic locally learned aliases (from previous confirmed runs)
        if (context != null) {
            runCatching {
                for ((k, v) in prefs(context).all) {
                    val pkg = v as? String ?: continue
                    if (k.length >= 2) checkAlias(k, listOf(pkg))
                }
            }
        }
        // 2. Built-in CN/EN/abbreviation aliases
        for ((alias, pkgs) in builtInAliases) {
            checkAlias(alias, pkgs)
        }
        return hits.values.toList()
    }

    /** Crystallize a verified alias -> package mapping locally after successful open_app. */
    fun remember(context: Context?, alias: String, packageName: String) {
        if (context == null || packageName.isBlank()) return
        val key = PlanApplications.folded(alias)
        if (key.length !in 2..24) return
        runCatching {
            val sp = prefs(context)
            if (sp.all.size >= MAX_DYNAMIC_ENTRIES && !sp.contains(key)) return
            sp.edit().putString(key, packageName).apply()
        }
    }
}
