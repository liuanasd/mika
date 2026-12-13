package com.wangzan101.mika.settings

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility

/** Checks public Android capabilities and opens user-controlled settings. */
object AndroidPermissionGuide {

    data class Status(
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
        val pm = appCtx.getSystemService(PowerManager::class.java)
        val batteryOk = runCatching { pm?.isIgnoringBatteryOptimizations(appCtx.packageName) == true }.getOrDefault(false)
        val overlayOk = runCatching { Settings.canDrawOverlays(appCtx) }.getOrDefault(false)
        val nm = appCtx.getSystemService(NotificationManager::class.java)
        val notifOk = runCatching { nm?.areNotificationsEnabled() == true }.getOrDefault(false)
        val a11yOk = ScreenAccessibility.instance.value != null
        return Status(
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

    fun openNotifications(context: Context) {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!tryStart(context, intent)) openAppDetails(context)
    }

    fun openOverlayPermission(context: Context) {
        val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!tryStart(context, intent)) openAppDetails(context)
    }

    fun openAccessibilitySettings(context: Context) {
        if (!tryStart(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))) openAppDetails(context)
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
