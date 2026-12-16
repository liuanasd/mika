package com.wangzan101.mika.capsule

import android.content.Context

/** Local layout preferences only. No task text, target app or device identifiers. */
internal object IslandPreferences {
    private const val EXPANDED = "default_expanded"
    private const val OFFSET = "safe_top_offset_dp"

    private const val ALWAYS = "always_on"
    private const val HIDE_FULLSCREEN = "hide_fullscreen"
    private const val VOICE = "hold_to_speak"
    private const val SECONDARY = "secondary_display_opt_in"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("mika_island_layout", Context.MODE_PRIVATE)

    fun expanded(context: Context) = prefs(context).getBoolean(EXPANDED, false)

    fun setExpanded(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(EXPANDED, value).apply()
    }

    fun offsetDp(context: Context) = prefs(context).getInt(OFFSET, 0).coerceIn(0, 32)

    fun setOffsetDp(context: Context, value: Int) {
        prefs(context).edit().putInt(OFFSET, value.coerceIn(0, 32)).apply()
    }

    fun alwaysOn(context: Context) = prefs(context).getBoolean(ALWAYS, false)
    fun autoHideFullscreen(context: Context) = prefs(context).getBoolean(HIDE_FULLSCREEN, true)
    fun voiceEnabled(context: Context) = prefs(context).getBoolean(VOICE, true)

    fun secondary(context: Context) = prefs(context).getBoolean(SECONDARY, true)
    fun setSecondary(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(SECONDARY, value).apply()
        if (!value) com.wangzan101.mika.cloud.SecondarySession.requestPrimary()
    }

    fun setAlwaysOn(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(ALWAYS, value).apply()
    }
    fun setAutoHideFullscreen(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(HIDE_FULLSCREEN, value).apply()
    }
    fun setVoiceEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(VOICE, value).apply()
    }
    fun observe(context: Context, onChange: () -> Unit): AutoCloseable {
        val pref = prefs(context)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key in setOf(ALWAYS, HIDE_FULLSCREEN, VOICE, EXPANDED, OFFSET, SECONDARY)) onChange()
        }
        pref.registerOnSharedPreferenceChangeListener(listener)
        return AutoCloseable { pref.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}
