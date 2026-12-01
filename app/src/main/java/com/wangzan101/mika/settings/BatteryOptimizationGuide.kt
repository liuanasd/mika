package com.wangzan101.mika.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * Battery optimization exemption & OEM background keep-alive guidance (especially OriginOS / iQOO).
 */
object BatteryOptimizationGuide {
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(PowerManager::class.java) ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun requestIgnoreIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun isOriginOsOrVivo(): Boolean {
        val brand = Build.BRAND.orEmpty().lowercase()
        val manufacturer = Build.MANUFACTURER.orEmpty().lowercase()
        return brand in setOf("vivo", "iqoo") || manufacturer in setOf("vivo", "iqoo")
    }

    /** Checklist steps for OriginOS (e.g. iQOO 11S Android 13) to prevent background kills. */
    fun originOsChecklist(): List<String> = listOf(
        "设置 → 电池 → 后台耗电管理 → 为 Mika 和 Shizuku 选择「允许后台高耗电」",
        "i管家 → 应用管理 → 权限管理 → 自启动 / 关联启动 → 开启 Mika 和 Shizuku",
        "最近任务列表 → 下拉锁定 Mika 和 Shizuku 卡片，防止系统一键清理杀进程",
        "设置 → 电池 → 电池优化 → 将 Mika 设为「不优化」",
    )
}
