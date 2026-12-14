package com.wangzan101.mika.settings

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Owner-controlled safety policy & anti-ban pacing switches.
 *
 * S1 / S2 / S3 sensitive-operation overrides are ALL OFF by default (strict protection).
 * Anti-ban pacing is ON by default to protect accounts on platforms like BOSS Zhipin.
 */
data class SafetyPolicy(
    val allowS1: Boolean = false,
    val allowS2: Boolean = false,
    val allowS3: Boolean = false,
    val antiBanEnabled: Boolean = true,
) {
    val allowAllSensitive: Boolean get() = allowS1 && allowS2 && allowS3

    fun overrideHeaderValue(): String? {
        val parts = buildList {
            if (allowS1) add("s1")
            if (allowS2) add("s2")
            if (allowS3) add("s3")
        }
        return if (parts.isEmpty()) null else parts.joinToString(",")
    }

    fun allowedSummary(): String {
        val enabled = buildList {
            if (allowS1) add("S1")
            if (allowS2) add("S2")
            if (allowS3) add("S3")
        }
        return when {
            enabled.isEmpty() -> "默认全部关闭（严格保护）"
            allowAllSensitive -> "已全部允许（执行放行 · 训练自动脱敏）"
            else -> "已由你允许：${enabled.joinToString(" / ")}"
        }
    }
}

object SafetyPreferences {
    private const val PREFS_NAME = "mika_safety_prefs"
    private const val KEY_ALLOW_S1 = "allow_s1"
    private const val KEY_ALLOW_S2 = "allow_s2"
    private const val KEY_ALLOW_S3 = "allow_s3"
    private const val KEY_ANTI_BAN = "anti_ban_enabled"

    @Volatile
    private var prefs: SharedPreferences? = null

    private val mutable = MutableStateFlow(SafetyPolicy())
    val state: StateFlow<SafetyPolicy> = mutable.asStateFlow()

    fun init(context: Context) {
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = sp
        mutable.value = readFrom(sp)
    }

    fun current(): SafetyPolicy = mutable.value

    fun setAllowS1(context: Context, allow: Boolean) = update(context) { it.copy(allowS1 = allow) }
    fun setAllowS2(context: Context, allow: Boolean) = update(context) { it.copy(allowS2 = allow) }
    fun setAllowS3(context: Context, allow: Boolean) = update(context) { it.copy(allowS3 = allow) }
    fun setAntiBanEnabled(context: Context, enabled: Boolean) = update(context) { it.copy(antiBanEnabled = enabled) }

    /** Test-only override helper so unit tests can exercise S1/S2/S3 & anti-ban deterministically. */
    internal fun overrideForTest(policy: SafetyPolicy) {
        prefs = null
        mutable.value = policy
    }

    private fun update(context: Context, transform: (SafetyPolicy) -> SafetyPolicy) {
        val sp = prefs ?: context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).also { prefs = it }
        val next = transform(mutable.value)
        mutable.value = next
        sp.edit()
            .putBoolean(KEY_ALLOW_S1, next.allowS1)
            .putBoolean(KEY_ALLOW_S2, next.allowS2)
            .putBoolean(KEY_ALLOW_S3, next.allowS3)
            .putBoolean(KEY_ANTI_BAN, next.antiBanEnabled)
            .apply()
    }

    private fun readFrom(sp: SharedPreferences): SafetyPolicy = SafetyPolicy(
        allowS1 = sp.getBoolean(KEY_ALLOW_S1, false),
        allowS2 = sp.getBoolean(KEY_ALLOW_S2, false),
        allowS3 = sp.getBoolean(KEY_ALLOW_S3, false),
        antiBanEnabled = sp.getBoolean(KEY_ANTI_BAN, true),
    )
}
