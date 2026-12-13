package com.wangzan101.mika.cloud

import android.os.Build
import java.util.concurrent.TimeUnit

/** Compatibility hints only. Never derive authorization from a phone's model,
 * region, brand or a remotely supplied label. Only the enum leaves the device. */
internal object V2RomFamily {
    @Volatile private var cached: String? = null
    @Volatile private var lastUnknownAt = -1L

    // A first fork during a busy app startup can time out. Do not cache a
    // transient miss for the lifetime of the app. Only positive OEM signals
    // qualify; there is no brand-only or claimed-model inference.
    val current: String?
        get() = cached ?: synchronized(this) {
            if (cached != null) return@synchronized cached
            val now = android.os.SystemClock.elapsedRealtime()
            if (lastUnknownAt >= 0 && now - lastUnknownAt < 2_000) return@synchronized null
            detect().also { if (it != null) cached = it else lastUnknownAt = now }
        }

    private fun detect(): String? {
        val display = Build.DISPLAY.orEmpty()
        val vendors = setOf(Build.BRAND.orEmpty().lowercase(), Build.MANUFACTURER.orEmpty().lowercase())
        return when {
            display.contains("OriginOS", true) || vendors.any { it == "vivo" || it == "iqoo" } &&
                prop("ro.vivo.os.build.display.id").contains("OriginOS", true) -> "OriginOS"
            display.contains("HyperOS", true) || vendors.any { it == "xiaomi" || it == "redmi" || it == "poco" } &&
                prop("ro.mi.os.version.name").startsWith("OS") -> "HyperOS"
            display.contains("ColorOS", true) || "oppo" in vendors &&
                prop("ro.build.version.opporom").startsWith("V") -> "ColorOS"
            display.contains("HarmonyOS", true) || vendors.any { it == "huawei" || it == "honor" } &&
                prop("hw_sc.build.platform.version").isNotBlank() -> "HarmonyOS"
            display.contains("OneUI", true) || "samsung" in vendors &&
                (prop("ro.build.version.oneui").toIntOrNull() ?: 0) > 0 -> "OneUI"
            Build.PRODUCT.startsWith("aosp_") && Build.BRAND.equals("Android", true) -> "AOSP"
            else -> null // no enrollment for ambiguous skins (e.g. Funtouch vs OriginOS)
        }
    }

    private fun prop(key: String): String = runCatching {
        val process = ProcessBuilder("/system/bin/getprop", key).start()
        try {
            if (!process.waitFor(500, TimeUnit.MILLISECONDS) || process.exitValue() != 0) ""
            else process.inputStream.bufferedReader().use { it.readLine().orEmpty().take(96).trim() }
        } finally {
            process.destroy()
        }
    }.getOrDefault("")
}
