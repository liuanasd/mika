package com.wangzan101.mika.settings

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility

/**
 * OriginOS / vivo / iQOO 后台保活自检与一键设置跳转工具：
 * 配合 Aura 现有的 WakeLock + TaskService 前台常驻通知，逐项核查电池优化、悬浮窗、无障碍、通知及
 * OriginOS 专属「后台高耗电允许 / 自启动 / 多任务加锁」，防止长任务在息屏或后台被系统冻结强杀。
 */
object OriginOsKeepAliveGuide {

    data class Status(
        val isOriginOsDevice: Boolean,
        val ignoringBatteryOpt: Boolean,
        val overlayGranted: Boolean,
        val notificationsEnabled: Boolean,
        val accessibilityAlive: Boolean,
    ) {
        val readyCount: Int
            get() = listOf(ignoringBatteryOpt, overlayGranted, notificationsEnabled, accessibilityAlive).count { it }
        val totalChecks: Int get() = 4
        val allReady: Boolean get() = readyCount == totalChecks
    }

    fun inspect(context: Context): Status {
        val appCtx = context.applicationContext
        val brand = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase()
        val isOriginOs = "vivo" in brand || "iqoo" in brand
        val pm = appCtx.getSystemService(PowerManager::class.java)
        val batteryOk = runCatching { pm?.isIgnoringBatteryOptimizations(appCtx.packageName) == true }.getOrDefault(false)
        val overlayOk = runCatching { Settings.canDrawOverlays(appCtx) }.getOrDefault(false)
        val nm = appCtx.getSystemService(NotificationManager::class.java)
        val notifOk = runCatching { nm?.areNotificationsEnabled() == true }.getOrDefault(true)
        val a11yOk = ScreenAccessibility.instance.value != null
        return Status(
            isOriginOsDevice = isOriginOs,
            ignoringBatteryOpt = batteryOk,
            overlayGranted = overlayOk,
            notificationsEnabled = notifOk,
            accessibilityAlive = a11yOk,
        )
    }

    fun openBatteryOptimization(context: Context) {
        val pkgUri = Uri.parse("package:${context.packageName}")
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!tryStart(context, direct)) {
            tryStart(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                || openAppDetails(context)
        }
    }

    /** 尝试直达 vivo / iQOO OriginOS「后台高耗电管理」；非 vivo 或版本差异时优雅降级到应用详情页。 */
    fun openOriginOsHighPower(context: Context) {
        val candidates = listOf(
            ComponentName("com.vivo.abe", "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity"),
            ComponentName("com.iqoo.powersaving", "com.iqoo.powersaving.PowerSavingManagerActivity"),
            ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
        )
        for (cn in candidates) {
            val intent = Intent().setComponent(cn).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (tryStart(context, intent)) return
        }
        openAppDetails(context)
    }

    /** 尝试直达 vivo / iQOO OriginOS「自启动管理」；失败回退应用详情页。 */
    fun openOriginOsAutostart(context: Context) {
        val candidates = listOf(
            ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
            ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            ComponentName("com.iqoo.secure", "com.iqoo.secure.MainActivity"),
        )
        for (cn in candidates) {
            val intent = Intent().setComponent(cn).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (tryStart(context, intent)) return
        }
        openAppDetails(context)
    }

    fun openOverlayPermission(context: Context) {
        val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!tryStart(context, intent)) openAppDetails(context)
    }

    fun openAccessibilitySettings(context: Context) {
        tryStart(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun openAppDetails(context: Context): Boolean = tryStart(
        context,
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )

    private fun tryStart(context: Context, intent: Intent): Boolean = runCatching {
        context.startActivity(intent)
        true
    }.getOrDefault(false)
}
