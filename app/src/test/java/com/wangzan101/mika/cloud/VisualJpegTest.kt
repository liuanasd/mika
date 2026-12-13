package com.wangzan101.mika.cloud

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VisualJpegTest {
    private fun octets(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    private val start = octets(255, 216)
    private val frame = octets(255, 192, 0, 11, 8, 0, 16, 0, 16, 1, 1, 17, 0)
    private val scan = octets(255, 218, 0, 8, 1, 1, 0, 0, 63, 0)
    private val data = octets(2, 255, 0, 3, 255, 208, 4, 255, 217)

    @Test fun stripsOnlyMetadataAndScrubsUnusedTail() {
        val public = start + frame + scan + data
        for (marker in (0xe0..0xef) + 0xfe) {
            val metadata = octets(255, marker, 0, 6, 90, 255, 217, 35)
            val encoded = start + metadata + frame + metadata + scan + data
            assertEquals(public.size, VisualJpeg.stripMetadata(encoded))
            assertArrayEquals(public, encoded.copyOf(public.size))
            assertTrue(encoded.drop(public.size).all { it.toInt() == 0 })
        }
        assertEquals(public.size, VisualJpeg.stripMetadata(public))
    }

    @Test fun rejectsTruncationExtraImagesAndMetadataInsideScan() {
        val head = start + frame + scan
        val complete = head + data
        for (size in complete.indices) assertNull(VisualJpeg.stripMetadata(complete.copyOf(size)))
        assertNull(VisualJpeg.stripMetadata(complete + complete))
        assertNull(VisualJpeg.stripMetadata(start + octets(255, 225, 255, 250) + frame + scan + data))
        assertNull(VisualJpeg.stripMetadata(head + octets(1, 255, 226, 0, 2) + data))
        assertNull(VisualJpeg.stripMetadata(start + scan + data))
    }
}
