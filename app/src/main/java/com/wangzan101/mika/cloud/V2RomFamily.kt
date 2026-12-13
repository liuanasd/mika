package com.wangzan101.mika.cloud

import android.os.Build
import java.util.concurrent.TimeUnit

/** Compatibility hints only. Never derive authorization from a phone's model,
 * region, brand or a remotely supplied label. Only the enum leaves the device. */
internal object V2RomFamily {
    val current: String? by lazy {
        val display = Build.DISPLAY.orEmpty()
        when {
            display.contains("OriginOS", true) || prop("ro.vivo.os.build.display.id").contains("OriginOS", true) -> "OriginOS"
            display.contains("HyperOS", true) || prop("ro.mi.os.version.name").startsWith("OS") -> "HyperOS"
            display.contains("ColorOS", true) || (Build.MANUFACTURER.equals("OPPO", true) && prop("ro.build.version.opporom").startsWith("V")) -> "ColorOS"
            display.contains("HarmonyOS", true) || prop("hw_sc.build.platform.version").isNotBlank() -> "HarmonyOS"
            display.contains("OneUI", true) || (prop("ro.build.version.oneui").toIntOrNull() ?: 0) > 0 -> "OneUI"
            Build.PRODUCT.startsWith("aosp_") && Build.BRAND.equals("Android", true) -> "AOSP"
            else -> null // no enrollment for ambiguous skins (e.g. Funtouch vs OriginOS)
        }
    }

    private fun prop(key: String): String = runCatching {
        val process = ProcessBuilder("/system/bin/getprop", key).start()
        try {
            if (!process.waitFor(100, TimeUnit.MILLISECONDS) || process.exitValue() != 0) ""
            else process.inputStream.bufferedReader().use { it.readLine().orEmpty().take(96).trim() }
        } finally {
            process.destroy()
        }
    }.getOrDefault("")
}
