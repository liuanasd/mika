package com.wangzan101.mika.core.device

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Old unlock flags are always false. New clients may consume the separate wake-only flag. */
fun DeviceAccessResult.toJson() = buildJsonObject {
    put("status", this@toJson.status)
    put("enabled", false)
    put("unlock_enabled", false)
    put("wake_enabled", this@toJson.enabled)
    put("credential_configured", false)
    put("attempt_blocked", false)
    this@toJson.state?.let { s -> putJsonObject("device") {
        put("interactive", s.interactive); put("keyguard_showing", s.keyguardShowing)
        put("device_locked", s.deviceLocked); put("secure", s.secure)
        put("helper_available", s.helperAvailable); put("user_unlocked", s.userUnlocked); put("ready", s.ready)
    } }
}
