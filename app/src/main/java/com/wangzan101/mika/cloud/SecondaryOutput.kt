package com.wangzan101.mika.cloud

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface

/**
 * A non-secure, own-content-only VD will never mirror the default display or present
 * Android secure layers. Its producer needs a sink even when folded. Folded frames
 * are returned unopened to BufferQueue: no bitmap, preview blit, polling or cache.
 *
 * Never connect the producer directly to the island surface: even a one-frame leak
 * while the owner or a credential prompt changes is unacceptable.
 */
internal class SecondaryOutput(
    val width: Int, val height: Int, val dpi: Int,
    private val verify: () -> SecondaryPolicy.Proof?,
    private val constrained: () -> Boolean,
) : AutoCloseable {
    private fun sink() = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2,
        HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
    private var reader = sink()
    val surface: Surface get() = reader.surface
    private val worker = HandlerThread("MikaIslandOutput").apply { start() }
    private val handler = Handler(worker.looper)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val preview = SecondaryPolicy.PreviewLease()
    private var presented = false
    private var posted = 0L
    private var sinceMs = 0L
    @Volatile private var stopped = false
    @Volatile private var closed = false
    private var view: Surface? = null
    private var opened = 0L
    @Volatile private var lastInput = 0L
    private var nextAt = 0L

    init { reader.setOnImageAvailableListener(::receive, handler) }

    /** Swap to a fresh sink after opening, so a stationary window produces a fresh frame.
     * Old surfaces, reader references and frames cannot move between preview sessions. */
    @Synchronized fun attach(target: Surface, install: (Surface) -> Boolean) {
        if (closed || stopped || !target.isValid) return
        clear()
        posted = 0
        sinceMs = SystemClock.elapsedRealtime()
        view = target
        val ticket = preview.begin()
        handler.post {
            if (!synchronized(this) { preview.owns(ticket) }) return@post
            val candidate = runCatching { sink() }.getOrNull() ?: return@post
            if (!runCatching {
                    synchronized(this) { preview.owns(ticket) } && install(candidate.surface)
                }.getOrDefault(false)) {
                candidate.close()
                return@post
            }
            // A Binder call can finish after the island has folded or reopened. Keep
            // draining that sink, but never let its completion reopen the old preview.
            val old = reader
            reader = candidate
            old.close()
            nextAt = 0L
            synchronized(this) {
                if (!stopped && !closed) {
                    reader.setOnImageAvailableListener(::receive, handler)
                    preview.installed(ticket)
                }
            }
        }
    }

    @Synchronized fun detach(target: Surface? = null) {
        if (target != null && view !== target) return
        preview.detach()
        if (view != null && com.wangzan101.mika.DevPrivacyFence.enabled)
            android.util.Log.i("MikaSideDisplay", "preview_detached posts=$posted duration_ms=" +
                (SystemClock.elapsedRealtime() - sinceMs))
        clear()
        view = null
    }

    @Synchronized fun clear() {
        preview.invalidate()
        opened = System.nanoTime()
        val s = view
        if (presented && s != null && s.isValid) runCatching {
            val canvas = s.lockHardwareCanvas()
            try { canvas.drawColor(Color.BLACK) } finally { s.unlockCanvasAndPost(canvas) }
        }
        presented = false
    }

    @Synchronized fun stop() {
        if (stopped) return
        stopped = true
        detach()
        // Do not acquire further buffers while a protected task is handed back to the owner.
        handler.post { if (!closed) runCatching { reader.setOnImageAvailableListener(null, null) } }
    }

    fun action() { lastInput = SystemClock.elapsedRealtime() }

    private fun receive(source: ImageReader) {
        try {
            val latest = synchronized(this) {
                if (stopped || closed || reader !== source) return
                source.acquireLatestImage()
            }
            latest?.use { image ->
                val ticket = synchronized(this) { preview.frame } ?: return
                val now = SystemClock.elapsedRealtime()
                if (now < nextAt) return
                nextAt = now + (SecondaryPolicy.presentationMs(true, now-lastInput <= 850, constrained()) ?: return)
                val before = verify()
                val frame = synchronized(this) {
                    // Verification can block on Binder. Recheck the lease before touching
                    // the hardware buffer, even when the old tree was safe.
                    if (preview.frame !== ticket || view?.isValid != true) return
                    if (before?.admissible() != true || image.timestamp < opened) { clear(); return }
                    image.hardwareBuffer?.use { Bitmap.wrapHardwareBuffer(it, null) } ?: return
                }
                try {
                    val after = verify()
                    synchronized(this) {
                        val s = view ?: return
                        if (preview.frame !== ticket || !s.isValid) return
                        if (!SecondaryPolicy.show(before, after, opened, image.timestamp, System.nanoTime())) {
                            clear()
                            return
                        }
                        val canvas = s.lockHardwareCanvas()
                        try {
                            canvas.drawColor(Color.BLACK)
                            val scale = minOf(canvas.width.toFloat()/frame.width, canvas.height.toFloat()/frame.height)
                            val dx = (canvas.width-frame.width*scale).toInt()/2
                            val dy = (canvas.height-frame.height*scale).toInt()/2
                            canvas.drawBitmap(frame, null, Rect(dx, dy, canvas.width-dx, canvas.height-dy), paint)
                            presented = true
                        } finally { s.unlockCanvasAndPost(canvas) }
                        posted++
                    }
                } finally { frame.recycle() }
            }
        } catch (_: Exception) { clear() }
    }

    @Synchronized override fun close() {
        if (closed) return
        stopped = true
        closed = true
        detach()
        handler.post {
            reader.close()
            worker.quitSafely()
        }
    }
}
