package com.wangzan101.mika.cap.phone.a11y

import android.graphics.BitmapFactory
import android.util.Log
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.core.screen.vision.SomAnnotator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class RealDeviceLandscapeOcrTest {
    @Test
    fun overlayTemporaryHideFromBackgroundThreadDoesNotThrow(): Unit = runBlocking {
        val toggle = OverlayExclusion.temporaryHideOverlay
        withContext(Dispatchers.IO) {
            toggle?.invoke(true)
            toggle?.invoke(false)
        }
    }

    @Test
    fun landscapeGameScreenshotOcrAndSom(): Unit = runBlocking {
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        val shotFile = File(appContext.cacheDir, "sgame_live.png")
        assumeTrue("Missing ${shotFile.absolutePath}", shotFile.isFile && shotFile.length() > 0L)

        val bmp = BitmapFactory.decodeFile(shotFile.absolutePath)
        checkNotNull(bmp) { "Failed to decode ${shotFile.absolutePath}" }
        val w = bmp.width
        val h = bmp.height
        assertTrue("Expected landscape screenshot (width > height), got ${w}x$h", w > h)

        val rotDeg = DisplayRotationMath.ocrRotationDegrees(w, h, w, h, Surface.ROTATION_90)
        assertEquals(0, rotDeg)

        val ocr = PhoneOcr.read(bmp, rotDeg)
        val somBoxes = SomAnnotator.merge(emptyList(), ocr, emptyList())
        Log.i(TAG, "Captured ${w}x$h rot=$rotDeg ocrLines=${ocr.size} somBoxes=${somBoxes.size}")
        somBoxes.forEach { box ->
            Log.i(TAG, "[${box.id}] \"${box.label}\" (${box.normCenterX}, ${box.normCenterY}) bounds=${box.bounds}")
        }
        assertTrue("Expected OCR lines on landscape game frame", ocr.isNotEmpty())
        assertTrue("Expected SoM boxes on landscape game frame", somBoxes.isNotEmpty())
    }

    private companion object {
        const val TAG = "RealDeviceOcrTest"
    }
}
