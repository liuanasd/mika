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
import com.wangzan101.mika.media.copyStridedFrame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Structured VirtualDisplay capture outcome carrying explicit frame freshness and live dimensions
 * so callers never mistake a stale pre-action buffer for a fresh post-action frame.
 */
internal data class SecondaryCaptureResult(
    val jpeg: ByteArray,
    val frameSeq: Long,
    val fresh: Boolean,
    val width: Int,
    val height: Int,
)

/**
 * Pure frame freshness and dimension tracker for VirtualDisplay capture.
 * Separates frame arrival sequence, last consumed sequence, and resize invalidation so both
 * runtime capture and deterministic JVM tests verify freshness without Android ImageReader.
 */
internal class SecondaryFrameFreshnessTracker(initialWidth: Int, initialHeight: Int) {
    @Volatile var width: Int = initialWidth
        private set
    @Volatile var height: Int = initialHeight
        private set
    private var hasFrame: Boolean = false
    private var latestSeq: Long = 0L
    private var lastConsumedSeq: Long = 0L

    @Synchronized fun onFrameArrived(frameWidth: Int = width, frameHeight: Int = height): Long {
        if (frameWidth > 0 && frameHeight > 0 && (frameWidth != width || frameHeight != height)) {
            width = frameWidth
            height = frameHeight
        }
        hasFrame = true
        latestSeq++
        return latestSeq
    }

    @Synchronized fun onResized(newWidth: Int, newHeight: Int): Boolean {
        if (newWidth <= 0 || newHeight <= 0) return false
        val changed = newWidth != width || newHeight != height
        width = newWidth
        height = newHeight
        hasFrame = false
        latestSeq = 0L
        lastConsumedSeq = 0L
        return changed
    }

    @Synchronized fun reset() {
        hasFrame = false
        latestSeq = 0L
        lastConsumedSeq = 0L
    }

    @Synchronized fun baselineSeq(): Long = lastConsumedSeq

    @Synchronized fun needsWait(preferFresh: Boolean): Boolean =
        !hasFrame || (preferFresh && latestSeq <= lastConsumedSeq)

    @Synchronized fun isFreshSince(baseline: Long): Boolean = hasFrame && latestSeq > baseline

    @Synchronized fun currentSeq(): Long = latestSeq

    @Synchronized fun markConsumed(seq: Long) {
        if (seq > lastConsumedSeq) lastConsumedSeq = seq
    }
}

/**
 * A non-secure, own-content-only VD will never mirror the default display or present
 * Android secure layers. Its producer needs a sink even when folded. Folded frames
 * are returned unopened to BufferQueue: no bitmap, preview blit, polling or cache.
 *
 * Never connect the producer directly to the island surface: even a one-frame leak
 * while the owner or a credential prompt changes is unacceptable.
 */
internal class SecondaryOutput(
    @Volatile var width: Int, @Volatile var height: Int, @Volatile var dpi: Int,
    private val verify: () -> SecondaryPolicy.Proof?,
    private val captureMode: Boolean = false,
    private val constrained: () -> Boolean,
) : AutoCloseable {
    // v4.4 C07-2: preview lifecycle (collapse never stops the secondary task).
    val previewLifecycle = SecondaryPreviewLifecycle()
    private fun sink() = if (captureMode) {
        // Standard CPU-readable 4-buffer ImageReader (same proven pipeline as AgentDisplay):
        // avoids Qualcomm Adreno UBWC GPU-only HardwareBuffer stalls on Android 14-16 VirtualDisplays.
        ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 4)
    } else {
        ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2,
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
    }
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
    // Continuous single-buffer latest frame for Zero-A11y pure-vision VirtualDisplay capture.
    // JPEG encoding happens on-demand in captureJpeg() (once per AI step), never on every 60fps render.
    // Recycled and cleared on every clear()/stop()/close().
    private var stridedBitmap: Bitmap? = null
    private var scratch: ByteBuffer? = null
    private var hasCapturedFrame: Boolean = false
    private val freshness = SecondaryFrameFreshnessTracker(width, height)
    private val coalescer = FoldedFrameCoalescer(FOLDED_CAPTURE_INTERVAL_MS)
    @Volatile private var drainScheduled = false
    private val deferredDrain = Runnable {
        drainScheduled = false
        receive(reader, forceDrain = true)
    }
    private val frameWaiter = AtomicReference<CompletableDeferred<Long>?>(null)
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
        clear(clearCapture = false)
        posted = 0
        mapped = 0
        sinceMs = SystemClock.elapsedRealtime()
        view = target
        val ticket = preview.begin()
        handler.post {
            if (!synchronized(this) { preview.owns(ticket) }) return@post
            val candidate = runCatching { sink() }.getOrNull() ?: return@post
            val installed = runCatching {
                synchronized(this) { preview.owns(ticket) } && install(candidate.surface)
            }.getOrDefault(false)
            DevTraceLog.i("MikaSideDisplay", "preview_attach_result installed=$installed captureMode=$captureMode")
            if (!installed) {
                candidate.close()
                return@post
            }
            // A Binder call can finish after the island has folded or reopened. Keep
            // draining that sink, but never let its completion reopen the old preview.
            val old: ImageReader
            synchronized(this) {
                old = reader
                reader = candidate
                cadence.reset()
                if (!stopped && !closed) {
                    reader.setOnImageAvailableListener(::receive, handler)
                    preview.installed(ticket)
                }
            }
            old.close()
            // Drain any initial buffer already queued during resizeDisplay() so static screens render immediately.
            handler.post { receive(candidate) }
        }
    }

    @Synchronized fun detach(target: Surface? = null) {
        if (target != null && view !== target) return
        previewLifecycle.onCollapsePreview()
        val current = view ?: return
        preview.detach()
        vote(current, SecondaryPolicy.previewHz(false, false, false))
        if (com.wangzan101.mika.DevPrivacyFence.enabled) {
            val msg = "preview_detached maps=$mapped posts=$posted duration_ms=" +
                (SystemClock.elapsedRealtime() - sinceMs)
            android.util.Log.i("MikaSideDisplay", msg)
            DevTraceLog.i("MikaSideDisplay", msg)
        }
        clear(clearCapture = false)
        view = null
        foldedAt = SystemClock.elapsedRealtime()
        foldedMapped = mapped
        foldedPosts = posted
    }

    @Synchronized fun onResized(newWidth: Int, newHeight: Int, newDpi: Int = dpi) {
        if (newWidth <= 0 || newHeight <= 0) return
        val changed = newWidth != width || newHeight != height || newDpi != dpi
        width = newWidth
        height = newHeight
        dpi = newDpi
        if (changed) {
            freshness.onResized(newWidth, newHeight)
            clear(clearCapture = true)
            DevTraceLog.i("MikaSideDisplay", "vd_resized width=$width height=$height dpi=$dpi")
        }
    }

    @Synchronized fun clear(clearCapture: Boolean = true) {
        preview.invalidate()
        opened = System.nanoTime()
        previewFramesSinceClear.set(0)
        if (clearCapture) {
            stridedBitmap?.let { if (!it.isRecycled) it.recycle() }
            stridedBitmap = null
            scratch = null
            hasCapturedFrame = false
            freshness.reset()
            coalescer.reset()
            drainScheduled = false
            handler.removeCallbacks(deferredDrain)
            frameWaiter.getAndSet(null)?.complete(0L)
        }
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
     * When [captureMode] is active, every rendered VirtualDisplay frame updates [stridedBitmap]
     * without dropping post-launch / post-gesture animations; if a newer frame already arrived
     * since the previous capture, it is encoded immediately without waiting for a timeout.
     */
    suspend fun captureJpeg(
        maxBytes: Int = VisualJpeg.MAX_BYTES,
        waitFreshMs: Long = 450L,
        preferFresh: Boolean = true,
    ): ByteArray? = captureResult(maxBytes, waitFreshMs, preferFresh)?.jpeg

    /**
     * Captures the latest VirtualDisplay frame directly from the ImageReader with explicit
     * [SecondaryCaptureResult.fresh] metadata so callers can distinguish a newly rendered frame
     * (`seq > baselineSeq`) from a timed-out stale buffer snapshot.
     */
    suspend fun captureResult(
        maxBytes: Int = VisualJpeg.MAX_BYTES,
        waitFreshMs: Long = 450L,
        preferFresh: Boolean = true,
    ): SecondaryCaptureResult? {
        if (closed || stopped) return null
        val bounded = maxBytes.coerceIn(16 * 1024, VisualJpeg.MAX_BYTES)
        val baselineSeq = freshness.baselineSeq()
        // Flush any deferred folded frame before snapshotting so the final frame before a
        // static screen is never lost behind the 80ms throttle window.
        if (captureMode && (drainScheduled || coalescer.hasDeferredPending())) {
            val flushed = CountDownLatch(1)
            handler.post {
                try {
                    handler.removeCallbacks(deferredDrain)
                    drainScheduled = false
                    receive(reader, forceDrain = true)
                } finally {
                    flushed.countDown()
                }
            }
            withContext(Dispatchers.IO) {
                runCatching { flushed.await(150L, TimeUnit.MILLISECONDS) }
            }
        }
        val needWait = synchronized(this) {
            !hasCapturedFrame || stridedBitmap == null || freshness.needsWait(preferFresh)
        }
        if (needWait) {
            val deferred = CompletableDeferred<Long>()
            frameWaiter.getAndSet(deferred)?.cancel()
            // Re-check after installing waiter to avoid missing a frame that raced right before getAndSet.
            val alreadyFresh = synchronized(this) {
                hasCapturedFrame && stridedBitmap != null && !freshness.needsWait(preferFresh)
            }
            if (!alreadyFresh) {
                withTimeoutOrNull(waitFreshMs) { deferred.await() }
            }
            frameWaiter.compareAndSet(deferred, null)
        }
        val snapshot: Triple<Bitmap, Long, Pair<Int, Int>>? = synchronized(this) {
            val current = stridedBitmap?.takeIf { hasCapturedFrame && !it.isRecycled } ?: return@synchronized null
            val cropW = width.coerceAtMost(current.width)
            val cropH = height.coerceAtMost(current.height)
            val copy = runCatching { Bitmap.createBitmap(current, 0, 0, cropW, cropH) }.getOrNull()
                ?: return@synchronized null
            Triple(copy, freshness.currentSeq(), cropW to cropH)
        }
        val (bitmap, seq, dims) = snapshot ?: return null
        val isFresh = seq > baselineSeq
        return try {
            val jpeg = VisualJpeg.encodeBounded(bitmap, bounded) ?: return null
            freshness.markConsumed(seq)
            SecondaryCaptureResult(
                jpeg = jpeg,
                frameSeq = seq,
                fresh = isFresh,
                width = dims.first,
                height = dims.second,
            )
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    @Synchronized fun stop() {
        if (stopped) return
        previewLifecycle.onTaskStopped()
        noteFoldedInterval()
        stopped = true
        drainScheduled = false
        handler.removeCallbacks(deferredDrain)
        detach()
        clear(clearCapture = true)
        // Do not acquire further buffers while a protected task is handed back to the owner.
        handler.post { if (!closed) runCatching { reader.setOnImageAvailableListener(null, null) } }
    }

    fun action() { lastInput = SystemClock.elapsedRealtime() }

    private fun receive(source: ImageReader) = receive(source, forceDrain = false)

    private fun receive(source: ImageReader, forceDrain: Boolean) {
        try {
            val deferDelayMs = synchronized(this) {
                if (stopped || closed || reader !== source) return
                val nowMs = SystemClock.elapsedRealtime()
                val previewOpen = preview.frame != null
                val waitingFresh = frameWaiter.get() != null
                if (captureMode && !forceDrain && !previewOpen && !waitingFresh && hasCapturedFrame) {
                    coalescer.deferDelayMs(nowMs)
                } else {
                    0L
                }
            }
            if (deferDelayMs > 0L) {
                // Leave the newer buffer queued in ImageReader instead of acquiring & dropping it;
                // schedule a single coalesced drain at the end of the 80ms window.
                if (!drainScheduled) {
                    drainScheduled = true
                    handler.postDelayed(deferredDrain, deferDelayMs)
                }
                return
            }
            val latest = synchronized(this) {
                if (stopped || closed || reader !== source) return
                if (drainScheduled) {
                    drainScheduled = false
                    handler.removeCallbacks(deferredDrain)
                }
                source.acquireLatestImage()
            }
            if (latest == null) {
                // If preview just attached on a static screen, present the cached capture frame immediately.
                val ticket = synchronized(this) { preview.frame }
                if (captureMode && ticket != null && posted == 0L && hasCapturedFrame) {
                    val before = verify()
                    if (before?.admissible() == true) {
                        val after = verify()
                        synchronized(this) {
                            val s = view ?: return
                            val bmp = stridedBitmap?.takeIf { hasCapturedFrame && !it.isRecycled } ?: return
                            if (preview.frame !== ticket || !s.isValid || posted > 0L) return
                            if (!SecondaryPolicy.show(before, after, opened, System.nanoTime(), System.nanoTime())) return
                            val hz = SecondaryPolicy.previewHz(true, false, constrained())
                            vote(s, hz)
                            val canvas = s.lockHardwareCanvas()
                            try {
                                canvas.drawColor(Color.BLACK)
                                val srcW = width.coerceAtMost(bmp.width)
                                val srcH = height.coerceAtMost(bmp.height)
                                val scale = minOf(canvas.width.toFloat() / srcW, canvas.height.toFloat() / srcH)
                                val dx = (canvas.width - srcW * scale).toInt() / 2
                                val dy = (canvas.height - srcH * scale).toInt() / 2
                                canvas.drawBitmap(bmp, Rect(0, 0, srcW, srcH), Rect(dx, dy, canvas.width - dx, canvas.height - dy), paint)
                                presented = true
                            } finally { s.unlockCanvasAndPost(canvas) }
                            posted++
                            previewFramesSinceClear.incrementAndGet()
                            DevTraceLog.i("MikaSideDisplay", "preview_first_frame source=cached width=$width height=$height")
                        }
                    }
                }
                return
            }
            latest.use { image ->
                val receivedNs = System.nanoTime()
                val needSnapshot = captureMode || frameWaiter.get() != null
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
                if (captureMode) {
                    val nowMs = SystemClock.elapsedRealtime()
                    val plane = image.planes[0]
                    val strideWidth = plane.rowStride / plane.pixelStride
                    val imgW = image.width.takeIf { it > 0 } ?: width
                    val imgH = image.height.takeIf { it > 0 } ?: height
                    var seq = 0L
                    var shouldDraw = false
                    synchronized(this) {
                        if (stopped || closed) return
                        if (imgW != width || imgH != height) {
                            width = imgW
                            height = imgH
                        }
                        if (drawPreview && (preview.frame !== ticket || view?.isValid != true || before?.admissible() != true)) {
                            drawPreview = false
                            if (ticket != null && before?.admissible() != true) clear(clearCapture = false)
                        }
                        var bmp = stridedBitmap
                        if (bmp == null || bmp.isRecycled || bmp.width != strideWidth || bmp.height != height) {
                            bmp?.let { if (!it.isRecycled) it.recycle() }
                            bmp = Bitmap.createBitmap(strideWidth, height, Bitmap.Config.ARGB_8888)
                            stridedBitmap = bmp
                        }
                        scratch = copyStridedFrame(bmp, plane.buffer, scratch)
                        hasCapturedFrame = true
                        coalescer.onDrained(nowMs)
                        seq = freshness.onFrameArrived(width, height)
                        if (drawPreview) {
                            mapped++
                            shouldDraw = true
                        }
                    }
                    if (seq == 1L || seq == 2L || seq == 5L || seq % 20L == 0L) {
                        DevTraceLog.i("MikaSideDisplay", "vd_frame seq=$seq size=${width}x${height} stride=$strideWidth")
                    }
                    if (seq > 0L) {
                        frameWaiter.getAndSet(null)?.complete(seq)
                    }
                    if (!shouldDraw) return
                    val after = verify()
                    synchronized(this) {
                        val s = view ?: return
                        val bmp = stridedBitmap?.takeIf { hasCapturedFrame && !it.isRecycled } ?: return
                        if (preview.frame !== ticket || !s.isValid) return
                        if (!SecondaryPolicy.show(before, after, opened, receivedNs, System.nanoTime())) {
                            clear(clearCapture = false)
                            return
                        }
                        vote(s, hz)
                        val canvas = s.lockHardwareCanvas()
                        try {
                            canvas.drawColor(Color.BLACK)
                            val srcW = width.coerceAtMost(bmp.width)
                            val srcH = height.coerceAtMost(bmp.height)
                            val scale = minOf(canvas.width.toFloat() / srcW, canvas.height.toFloat() / srcH)
                            val dx = (canvas.width - srcW * scale).toInt() / 2
                            val dy = (canvas.height - srcH * scale).toInt() / 2
                            canvas.drawBitmap(bmp, Rect(0, 0, srcW, srcH), Rect(dx, dy, canvas.width - dx, canvas.height - dy), paint)
                            presented = true
                        } finally { s.unlockCanvasAndPost(canvas) }
                        posted++
                        previewFramesSinceClear.incrementAndGet()
                        if (posted == 1L) {
                            DevTraceLog.i("MikaSideDisplay", "preview_first_frame width=$width height=$height")
                        }
                    }
                    return
                }

                // Legacy A11y zero-copy GPU preview path (captureMode == false).
                val frame = synchronized(this) {
                    if (stopped || closed) return
                    if (drawPreview && (preview.frame !== ticket || view?.isValid != true || before?.admissible() != true)) {
                        drawPreview = false
                        if (ticket != null && before?.admissible() != true) clear(clearCapture = false)
                    }
                    if (!drawPreview) return
                    mapped++
                    image.hardwareBuffer?.use { Bitmap.wrapHardwareBuffer(it, null) } ?: return
                }
                try {
                    val after = verify()
                    synchronized(this) {
                        val s = view ?: return
                        if (preview.frame !== ticket || !s.isValid) return
                        if (!SecondaryPolicy.show(before, after, opened, receivedNs, System.nanoTime())) {
                            clear(clearCapture = false)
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
                        if (posted == 1L) {
                            DevTraceLog.i("MikaSideDisplay", "preview_first_frame width=${frame.width} height=${frame.height}")
                        }
                    }
                } finally { frame.recycle() }
            }
        } catch (e: Exception) {
            DevTraceLog.i("MikaSideDisplay", "receive_error=${e.javaClass.simpleName}:${e.message}")
            frameWaiter.getAndSet(null)?.complete(0L)
            clear(clearCapture = false)
        }
    }

    @Synchronized override fun close() {
        if (closed) return
        stopped = true
        closed = true
        drainScheduled = false
        handler.removeCallbacks(deferredDrain)
        detach()
        handler.post {
            reader.close()
            worker.quitSafely()
        }
    }

    companion object {
        // Throttle folded background ImageReader copies to ~12.5fps (80ms) while keeping
        // expanded preview and active captureJpeg() requests at full 60fps.
        internal const val FOLDED_CAPTURE_INTERVAL_MS = 80L
    }
}

/**
 * Pure coalescing scheduler for folded VirtualDisplay frame throttling.
 * Guarantees the final frame arriving within [intervalMs] of the last copy is
 * NEVER dropped: it defers acquisition until the window elapses or an explicit
 * capture flush occurs.
 */
internal class FoldedFrameCoalescer(private val intervalMs: Long = SecondaryOutput.FOLDED_CAPTURE_INTERVAL_MS) {
    private var lastDrainMs: Long = Long.MIN_VALUE
    private var deferredPending: Boolean = false

    @Synchronized fun deferDelayMs(nowMs: Long): Long {
        if (lastDrainMs == Long.MIN_VALUE) return 0L
        val elapsed = nowMs - lastDrainMs
        if (elapsed in 0L until intervalMs) {
            deferredPending = true
            return (intervalMs - elapsed).coerceAtLeast(1L)
        }
        return 0L
    }

    @Synchronized fun onDrained(nowMs: Long) {
        lastDrainMs = nowMs
        deferredPending = false
    }

    @Synchronized fun hasDeferredPending(): Boolean = deferredPending

    @Synchronized fun reset() {
        lastDrainMs = Long.MIN_VALUE
        deferredPending = false
    }
}
