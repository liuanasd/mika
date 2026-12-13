package com.wangzan101.mika.capsule

import android.content.Context

/** Local layout preferences only. No task text, target app or device identifiers. */
internal object IslandPreferences {
    private const val EXPANDED = "default_expanded"
    private const val OFFSET = "safe_top_offset_dp"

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
}
