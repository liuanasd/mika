package com.wangzan101.mika.cap.phone.shell

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DisplayOrientationTest {
    @Test fun landscapeLetterboxTurnsPortraitDisplay() {
        assertEquals(1, DisplayOrientation.rotation(720, 1600, 0, 720, 324))
    }
    @Test fun portraitLetterboxTurnsItBack() {
        assertEquals(0, DisplayOrientation.rotation(720, 1600, 1, 324, 720))
    }
    @Test fun alreadyMatchingAxesLeaveSystemRotationAlone() {
        for (rotation in listOf(1, 3)) assertNull(DisplayOrientation.rotation(720, 1600, rotation, 1600, 720))
        for (rotation in listOf(0, 2)) assertNull(DisplayOrientation.rotation(720, 1600, rotation, 720, 1600))
    }
    @Test fun naturalLandscapeAndInvalidWindowsAreHandled() {
        assertEquals(1, DisplayOrientation.rotation(1600, 720, 0, 324, 720))
        assertNull(DisplayOrientation.rotation(720, 1600, 0, -1, -1))
        assertNull(DisplayOrientation.rotation(720, 1600, 0, 500, 500))
    }
    @Test fun fixedActivityOrientationFillsMissingWindowGeometry() {
        for (orientation in listOf(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE, ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE)) {
            assertEquals(1, DisplayOrientation.rotation(720, 1600, 0, -1, -1, orientation))
            assertNull(DisplayOrientation.rotation(720, 1600, 1, -1, -1, orientation))
        }
        for (orientation in listOf(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT, ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT,
            ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT)) {
            assertEquals(0, DisplayOrientation.rotation(720, 1600, 1, -1, -1, orientation))
            assertNull(DisplayOrientation.rotation(720, 1600, 0, -1, -1, orientation))
        }
    }
    @Test fun unconstrainedActivityOrientationDoesNotInventRotation() {
        for (orientation in listOf(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
            ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR, ActivityInfo.SCREEN_ORIENTATION_LOCKED)) {
            assertNull(DisplayOrientation.rotation(720, 1600, 0, -1, -1, orientation))
        }
    }
    @Test fun realWindowGeometryTakesPrecedenceOverUnconstrainedRequest() {
        assertEquals(1, DisplayOrientation.rotation(720, 1600, 0, 720, 324,
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED))
    }

    @Test fun nonLetterboxedFullscreenLandscapeGameRotatesViaManifestOrConfig() {
        // 王者荣耀等全屏横屏游戏：topActivityBoundsLetterboxed=false，Manifest 为 SENSOR_LANDSCAPE
        assertEquals(
            1,
            DisplayOrientation.rotation(
                bufferWidth = 720,
                bufferHeight = 1600,
                current = 0,
                appWidth = 0,
                appHeight = 0,
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
                manifestOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
                configOrientation = Configuration.ORIENTATION_PORTRAIT,
                letterboxed = false,
            ),
        )
        // 即使 Manifest 也未写，只要任务 Configuration 为横屏且当前在竖屏，也应转横屏
        assertEquals(
            1,
            DisplayOrientation.rotation(
                bufferWidth = 720,
                bufferHeight = 1600,
                current = 0,
                appWidth = 0,
                appHeight = 0,
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
                manifestOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
                configOrientation = Configuration.ORIENTATION_LANDSCAPE,
                letterboxed = false,
            ),
        )
    }

    @Test fun returningToUnspecifiedPortraitAppRestoresNaturalPortraitRotation() {
        // 从横屏游戏切回普通竖屏 App（UNSPECIFIED + 非 letterbox + Config 竖屏）时，安全归位到 0
        assertEquals(
            0,
            DisplayOrientation.rotation(
                bufferWidth = 720,
                bufferHeight = 1600,
                current = 1,
                appWidth = 0,
                appHeight = 0,
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
                manifestOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
                configOrientation = Configuration.ORIENTATION_PORTRAIT,
                letterboxed = false,
            ),
        )
        // 如果当前仍在横屏任务且 Configuration 仍为 LANDSCAPE，则保持横屏不乱跳
        assertNull(
            DisplayOrientation.rotation(
                bufferWidth = 720,
                bufferHeight = 1600,
                current = 1,
                appWidth = 0,
                appHeight = 0,
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
                manifestOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
                configOrientation = Configuration.ORIENTATION_LANDSCAPE,
                letterboxed = false,
            ),
        )
    }
}
