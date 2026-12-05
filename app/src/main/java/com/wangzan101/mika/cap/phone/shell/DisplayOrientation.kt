package com.wangzan101.mika.cap.phone.shell

import android.content.pm.ActivityInfo
import android.content.res.Configuration

/**
 * 后台屏不抢主屏焦点时,系统可能把横屏 Activity 缩在竖屏顶部(letterbox)或直接忽略转屏请求。
 * 按 letterbox 窗口比例 → 运行时 requestedOrientation → Manifest screenOrientation → Configuration.orientation 纠正虚拟屏方向。
 */
internal object DisplayOrientation {
    fun rotation(
        bufferWidth: Int,
        bufferHeight: Int,
        current: Int,
        appWidth: Int,
        appHeight: Int,
        requestedOrientation: Int = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
    ): Int? = rotation(
        bufferWidth = bufferWidth,
        bufferHeight = bufferHeight,
        current = current,
        appWidth = appWidth,
        appHeight = appHeight,
        requestedOrientation = requestedOrientation,
        manifestOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
        configOrientation = Configuration.ORIENTATION_UNDEFINED,
        letterboxed = true,
    )

    fun rotation(
        bufferWidth: Int,
        bufferHeight: Int,
        current: Int,
        appWidth: Int,
        appHeight: Int,
        requestedOrientation: Int,
        manifestOrientation: Int,
        configOrientation: Int,
        letterboxed: Boolean,
    ): Int? {
        if (bufferWidth == bufferHeight) return null
        val naturalLandscape = bufferWidth > bufferHeight
        val currentLandscape = if (current % 2 == 0) naturalLandscape else !naturalLandscape
        val reqLandscape = requestedLandscape(requestedOrientation)
        val manifestLandscape = requestedLandscape(manifestOrientation)
        val appLandscape = when {
            letterboxed && appWidth > 0 && appHeight > 0 && appWidth != appHeight -> appWidth > appHeight
            reqLandscape != null -> reqLandscape
            manifestLandscape != null -> manifestLandscape
            currentLandscape == naturalLandscape && configOrientation == Configuration.ORIENTATION_LANDSCAPE -> true
            currentLandscape != naturalLandscape && !letterboxed &&
                requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED &&
                manifestOrientation == ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED &&
                configOrientation != Configuration.ORIENTATION_LANDSCAPE -> naturalLandscape
            else -> return null
        }
        if (currentLandscape == appLandscape) return null
        return if (naturalLandscape == appLandscape) 0 else 1
    }

    internal fun requestedLandscape(orientation: Int): Boolean? = when (orientation) {
        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
        ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE,
        ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE -> true
        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
        ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT,
        ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT,
        ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT -> false
        else -> null
    }
}
