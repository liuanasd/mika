package com.wangzan101.mika.cloud

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream

/** Only for the single, locally rendered baseline JPEG from Bitmap.compress.
 * Android encoders may append APP segments (e.g. ICC profiles). The Relay
 * rejects metadata. Strip it on the phone without retaining a second frame. */
internal object VisualJpeg {
    const val MAX_BYTES = 80 * 1024

    fun stripMetadata(bytes: ByteArray): Int? {
        fun octet(i: Int) = bytes[i].toInt() and 255
        if (bytes.size < 6 || octet(0) != 0xff || octet(1) != 0xd8) return null
        var read = 2
        var write = 2
        var baseline = false
        while (read + 4 <= bytes.size) {
            if (octet(read) != 0xff) return null
            val marker = octet(read + 1)
            val length = (octet(read + 2) shl 8) or octet(read + 3)
            val end = read + 2 + length
            if (length < 2 || end > bytes.size) return null
            when (marker) {
                in 0xe0..0xef, 0xfe -> {
                    read = end
                    continue
                }
                0xc0 -> {
                    if (baseline || length < 11) return null
                    baseline = true
                }
                0xc4, 0xdb, 0xdd -> Unit // Huffman, quantization and restart tables.
                0xda -> {
                    if (!baseline || length < 8 || end >= bytes.size - 2) return null
                    // A single scan may contain stuffed bytes and restart markers only.
                    var i = end
                    while (i < bytes.size - 2) {
                        if (octet(i++) != 0xff) continue
                        if (i >= bytes.size - 2) return null
                        val code = octet(i++)
                        if (code != 0 && code !in 0xd0..0xd7) return null
                    }
                    if (octet(i) != 0xff || octet(i + 1) != 0xd9) return null
                    bytes.copyInto(bytes, write, read)
                    val size = write + bytes.size - read
                    bytes.fill(0, size)
                    return size
                }
                else -> return null
            }
            bytes.copyInto(bytes, write, read, end)
            write += end - read
            read = end
        }
        return null
    }

    /** v4.4 C08-1: encode a privacy-safe frame to a baseline JPEG bounded by maxBytes
     * (default 80 KiB). Scales down and lowers quality until it fits; every temporary
     * Bitmap copy is recycled in finally so native memory never leaks. The caller
     * retains ownership of [source]; it is never recycled or mutated here. */
    fun encodeBounded(source: Bitmap, maxBytes: Int = MAX_BYTES): ByteArray? {
        require(maxBytes in 1..MAX_BYTES)
        var scale = 1.0f
        while (scale >= 0.2f) {
            val w = maxOf(1, (source.width * scale).toInt())
            val h = maxOf(1, (source.height * scale).toInt())
            val scaled = if (scale == 1.0f) source else Bitmap.createScaledBitmap(source, w, h, true)
            val owned = scaled !== source
            try {
                val stream = object : ByteArrayOutputStream() {
                    fun scrub() { buf.fill(0); reset() }
                }
                for (quality in listOf(76, 60, 42, 28)) {
                    try {
                        if (!scaled.compress(Bitmap.CompressFormat.JPEG, quality, stream)) continue
                        val encoded = stream.toByteArray()
                        try {
                            val length = stripMetadata(encoded) ?: return null
                            if (length > maxBytes) continue
                            return encoded.copyOf(length)
                        } finally { encoded.fill(0) }
                    } finally { stream.scrub() }
                }
            } finally {
                if (owned && !scaled.isRecycled) scaled.recycle()
            }
            scale *= 0.75f
        }
        return null
    }

}
