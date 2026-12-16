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
import com.wangzan101.mika.capsule.SecondaryPreviewLifecycle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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
    // v4.4 C07-2: preview lifecycle (collapse never stops the secondary task).
    val previewLifecycle = SecondaryPreviewLifecycle()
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
    private val cadence = SecondaryPolicy.PreviewCadence()
    private var requestedHz = 0
    private var mapped = 0L
    private var foldedAt = SystemClock.elapsedRealtime()
    private var foldedMapped = 0L
    private var foldedPosts = 0L
    // On-demand single-frame JPEG cache for Zero-A11y pure-vision VirtualDisplay capture (<= 80 KiB).
    // Scrubbed & cleared on every clear()/stop()/close().
    private var latestJpeg: ByteArray? = null
    private var latestJpegAtMs: Long = 0L
    private val captureWaiter = AtomicReference<CompletableDeferred<ByteArray?>?>(null)
    private val captureMaxBytes = AtomicInteger(VisualJpeg.MAX_BYTES)
    private val previewFramesSinceClear = AtomicInteger(0)

    /** Called under the monitor only for the presentation Surface, never the input reader.
     * A vote is not a throttle. Unsupported displays still use the event-driven budget. */
    private fun vote(target: Surface, hz: Int) {
        if (requestedHz == hz) return
        requestedHz = hz
        if (android.os.Build.VERSION.SDK_INT >= 31 && target.isValid) runCatching {
            target.setFrameRate(hz.toFloat(), Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS)
        }
    }

    private fun noteFoldedInterval() {
        if (view == null && com.wangzan101.mika.DevPrivacyFence.enabled) {
            android.util.Log.i("MikaSideDisplay", "folded_maps=" + (mapped - foldedMapped) +
                " folded_posts=" + (posted - foldedPosts) + " duration_ms=" +
                (SystemClock.elapsedRealtime() - foldedAt))
        }
    }

    init { reader.setOnImageAvailableListener(::receive, handler) }

    /** Swap to a fresh sink after opening, so a stationary window produces a fresh frame.
     * Old surfaces, reader references and frames cannot move between preview sessions. */
    @Synchronized fun attach(target: Surface, install: (Surface) -> Boolean) {
        if (closed || stopped || !target.isValid) return
        if (!previewLifecycle.taskRunning) previewLifecycle.onTaskStarted()
        previewLifecycle.onExpandPreview()
        noteFoldedInterval()
        view?.let { vote(it, 0) }
        clear()
        posted = 0
        mapped = 0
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
            cadence.reset()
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
        previewLifecycle.onCollapsePreview()
        val current = view ?: return
        preview.detach()
        vote(current, SecondaryPolicy.previewHz(false, false, false))
        if (com.wangzan101.mika.DevPrivacyFence.enabled)
            android.util.Log.i("MikaSideDisplay", "preview_detached maps=$mapped posts=$posted duration_ms=" +
                (SystemClock.elapsedRealtime() - sinceMs))
        clear()
        view = null
        foldedAt = SystemClock.elapsedRealtime()
        foldedMapped = mapped
        foldedPosts = posted
    }

    @Synchronized fun clear() {
        preview.invalidate()
        opened = System.nanoTime()
        previewFramesSinceClear.set(0)
        latestJpeg?.fill(0)
        latestJpeg = null
        latestJpegAtMs = 0L
        captureWaiter.getAndSet(null)?.complete(null)
        val s = view
        if (s != null) vote(s, SecondaryPolicy.previewHz(false, false, false))
        if (presented && s != null && s.isValid) runCatching {
            val canvas = s.lockHardwareCanvas()
            try { canvas.drawColor(Color.BLACK) } finally { s.unlockCanvasAndPost(canvas) }
        }
        presented = false
    }

    /**
     * Captures the latest VirtualDisplay frame directly from the ImageReader into a
     * sanitized baseline JPEG (<= [maxBytes], no EXIF/ICC metadata, no screencap subprocess).
     * Waits up to [waitFreshMs] for a freshly rendered buffer; if the screen is stationary,
     * returns the most recent rendered buffer already received for this active task.
     */
    suspend fun captureJpeg(
        maxBytes: Int = VisualJpeg.MAX_BYTES,
        waitFreshMs: Long = 450L,
        preferFresh: Boolean = true,
    ): ByteArray? {
        if (closed || stopped) return null
        val bounded = maxBytes.coerceIn(16 * 1024, VisualJpeg.MAX_BYTES)
        captureMaxBytes.set(bounded)
        if (!preferFresh) {
            synchronized(this) {
                val cached = latestJpeg
                if (cached != null && SystemClock.elapsedRealtime() - latestJpegAtMs <= 1_500L) {
                    return cached.copyOf()
                }
            }
        }
        val deferred = CompletableDeferred<ByteArray?>()
        captureWaiter.getAndSet(deferred)?.cancel()
        val fresh = withTimeoutOrNull(waitFreshMs) { deferred.await() }
        if (fresh != null) return fresh
        captureWaiter.compareAndSet(deferred, null)
        return synchronized(this) { latestJpeg?.copyOf() }
    }

    @Synchronized fun stop() {
        if (stopped) return
        previewLifecycle.onTaskStopped()
        noteFoldedInterval()
        stopped = true
        detach()
        // Do not acquire further buffers while a protected task is handed back to the owner.
        handler.post { if (!closed) runCatching { reader.setOnImageAvailableListener(null, null) } }
    }

    fun action() { lastInput = SystemClock.elapsedRealtime() }

    private fun encodeHardwareFrame(hw: Bitmap, maxBytes: Int): ByteArray? {
        val soft = runCatching { hw.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return null
        return try {
            VisualJpeg.encodeBounded(soft, maxBytes)
        } finally {
            if (!soft.isRecycled) soft.recycle()
        }
    }

    private fun receive(source: ImageReader) {
        try {
            val latest = synchronized(this) {
                if (stopped || closed || reader !== source) return
                source.acquireLatestImage()
            }
            latest?.use { image ->
                val receivedNs = System.nanoTime()
                val waiter = captureWaiter.get()
                val needSnapshot = waiter != null || synchronized(this) { latestJpeg == null }
                val ticket = synchronized(this) { preview.frame }
                if (!needSnapshot && ticket == null) return

                var drawPreview = false
                var hz = 0
                if (ticket != null) {
                    val input = lastInput
                    val active = input > 0 && SystemClock.elapsedRealtime() - input in 0L..850L
                    hz = SecondaryPolicy.previewHz(true, active, constrained())
                    drawPreview = cadence.due(SystemClock.elapsedRealtimeNanos(), hz)
                }
                if (!needSnapshot && !drawPreview) return

                val before = if (drawPreview) verify() else null
                val frame = synchronized(this) {
                    if (stopped || closed) return
                    if (drawPreview && (preview.frame !== ticket || view?.isValid != true || before?.admissible() != true)) {
                        drawPreview = false
                        if (ticket != null && before?.admissible() != true) clear()
                    }
                    if (!needSnapshot && !drawPreview) return
                    if (drawPreview) mapped++
                    image.hardwareBuffer?.use { Bitmap.wrapHardwareBuffer(it, null) } ?: return
                }
                try {
                    if (needSnapshot && !stopped && !closed) {
                        val jpeg = encodeHardwareFrame(frame, captureMaxBytes.get())
                        if (jpeg != null) {
                            synchronized(this) {
                                if (!stopped && !closed) {
                                    latestJpeg?.fill(0)
                                    latestJpeg = jpeg
                                    latestJpegAtMs = SystemClock.elapsedRealtime()
                                }
                            }
                            captureWaiter.getAndSet(null)?.complete(jpeg.copyOf())
                        }
                    }
                    if (!drawPreview) return
                    val after = verify()
                    synchronized(this) {
                        val s = view ?: return
                        if (preview.frame !== ticket || !s.isValid) return
                        if (!SecondaryPolicy.show(before, after, opened, receivedNs, System.nanoTime())) {
                            clear()
                            return
                        }
                        vote(s, hz)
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
                        previewFramesSinceClear.incrementAndGet()
                    }
                } finally { frame.recycle() }
            }
        } catch (_: Exception) {
            captureWaiter.getAndSet(null)?.complete(null)
            clear()
        }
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
