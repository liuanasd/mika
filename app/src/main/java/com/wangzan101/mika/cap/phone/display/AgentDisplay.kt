package com.wangzan101.mika.cap.phone.display

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.wangzan101.mika.media.copyStridedFrame
import com.wangzan101.mika.shell.IMikaShell
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Agent 专用的虚拟屏。画面输出到本进程的 ImageReader,截图不依赖无障碍截图接口。
 * 使用高优先级显示帧线程 + 4 缓冲队列，帧率上限 ~90fps (FRAME_INTERVAL_MS = 11ms)，
 * 在高刷屏上提供丝滑的 AI 控屏预览与低延迟取帧。
 */
class AgentDisplay(
    private val shell: IMikaShell,
    @Volatile private var bufferWidth: Int,
    @Volatile private var bufferHeight: Int,
    private var dpi: Int,
    private val displayManager: DisplayManager,
) {
    private val thread = HandlerThread("agent-display", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    private var reader = ImageReader.newInstance(bufferWidth, bufferHeight, PixelFormat.RGBA_8888, IMAGE_READER_MAX_IMAGES)

    val displayId: Int

    // ImageReader 使用当前缓冲区的物理尺寸;应用的逻辑坐标随虚拟屏旋转,与主屏的方向无关。
    private val geometry get() = DisplayFrameGeometry(bufferWidth, bufferHeight,
        displayManager.getDisplay(displayId)?.rotation ?: Surface.ROTATION_0)
    val width: Int get() = geometry.width
    val height: Int get() = geometry.height

    private val _frames = MutableStateFlow<Bitmap?>(null)
    /** 实时画面:高刷限速 ~90 帧/秒,普通预览短边 ≤480，双栏调整虚拟屏后短边 ≤720。 */
    val frames: StateFlow<Bitmap?> = _frames.asStateFlow()

    /** 当前虚拟屏实际输出帧率（按 1 秒滑动窗口实时统计）。 */
    @Volatile var currentFps: Double = 0.0
        private set

    private val frameLock = Any()
    private var fullFrame: Bitmap? = null // 带行填充的整帧,宽 = rowStride / pixelStride
    private var scratch: ByteBuffer? = null // 缓冲比整帧短时垫用,只在帧线程上动
    private var hasFrame = false
    private var frameGeometry = DisplayFrameGeometry(bufferWidth, bufferHeight, Surface.ROTATION_0)
    private var lastProcessedAt = 0L
    private var fpsWindowStartMs = 0L
    private var fpsFrameCount = 0
    private var pending = false
    /** 虚拟屏生产者的单调时钟纳秒时间戳，与整帧和缩略帧一起在 frameLock 下发布。 */
    private var frameTimestampNanos = 0L
    @Volatile private var released = false

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var previewLimit = DEFAULT_PREVIEW_LIMIT
    internal val previewWidth get() = geometry.let { it.previewSize(it.previewWidth(previewLimit)).first }
    internal val previewHeight get() = geometry.let { it.previewSize(it.previewWidth(previewLimit)).second }

    private val process = Runnable {
        pending = false
        lastProcessedAt = SystemClock.uptimeMillis()
        processLatest()
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(changedId: Int) {
            if (released || changedId != displayId) return
            val capturedGeometry = geometry
            var refreshed = false
            synchronized(frameLock) {
                val bmp = fullFrame
                if (hasFrame && bmp != null && frameGeometry != capturedGeometry) {
                    frameGeometry = capturedGeometry
                    _frames.value = uprightDisplayFrame(bmp, capturedGeometry, capturedGeometry.previewWidth(previewLimit), paint)
                    refreshed = true
                }
            }
            if (refreshed) schedule()
        }
    }

    init {
        val id = try {
            shell.createDisplay(reader.surface, bufferWidth, bufferHeight, dpi)
        } catch (t: Throwable) {
            closeLocal()
            throw t
        }
        if (id < 0) {
            closeLocal()
            throw IllegalStateException("createDisplay failed")
        }
        displayId = id
        displayManager.registerDisplayListener(displayListener, handler)
        reader.setOnImageAvailableListener({ schedule() }, handler)
        // 建屏期间可能已经有帧排进来;先有正确的屏号,再处理这些帧。
        handler.post { schedule() }
    }

    /** 在帧线程上换接收器，保持同一 displayId 和应用任务；失败时继续使用旧画面。 */
    suspend fun resize(newWidth: Int, newHeight: Int, newDpi: Int): Boolean = kotlin.coroutines.suspendCoroutine { continuation ->
        if (released) { continuation.resumeWith(Result.success(false)); return@suspendCoroutine }
        val posted = handler.post {
            if (released) { continuation.resumeWith(Result.success(false)); return@post }
            val target = geometry.resized(newWidth, newHeight)
            if (bufferWidth == target.bufferWidth && bufferHeight == target.bufferHeight && dpi == newDpi) {
                continuation.resumeWith(Result.success(true)); return@post
            }
            var next: ImageReader? = null
            val resized = try {
                next = ImageReader.newInstance(target.bufferWidth, target.bufferHeight, PixelFormat.RGBA_8888, IMAGE_READER_MAX_IMAGES)
                if (!shell.resizeDisplay(displayId, next.surface, target.bufferWidth, target.bufferHeight, newDpi)) false else {
                    reader.setOnImageAvailableListener(null, null)
                    reader.close()
                    synchronized(frameLock) {
                        previewLimit = 720
                        bufferWidth = target.bufferWidth
                        bufferHeight = target.bufferHeight
                        dpi = newDpi
                        fullFrame?.recycle()
                        fullFrame = null
                        hasFrame = false
                        frameTimestampNanos = 0L
                        _frames.value = null
                    }
                    reader = next
                    next = null
                    reader.setOnImageAvailableListener({ schedule() }, handler)
                    schedule()
                    true
                }
            } catch (_: Exception) { false }
            finally { next?.close() }
            continuation.resumeWith(Result.success(resized))
        }
        if (!posted) continuation.resumeWith(Result.success(false))
    }

    private fun schedule() {
        if (pending || released) return
        pending = true
        val wait = lastProcessedAt + FRAME_INTERVAL_MS - SystemClock.uptimeMillis()
        if (wait > 0) handler.postDelayed(process, wait) else handler.post(process)
    }

    private fun processLatest() {
        if (released) return
        val image = try {
            reader.acquireLatestImage()
        } catch (t: Throwable) {
            // 没拿到新帧时沿用现有null/新鲜度保护;留下取帧失败证据,不把旧帧当新帧。
            Log.w(TAG, "acquireLatestImage failed: ${t.javaClass.simpleName}", t)
            null
        } ?: return
        try {
            val plane = image.planes[0]
            val strideWidth = plane.rowStride / plane.pixelStride
            val capturedGeometry = geometry
            synchronized(frameLock) {
                var bmp = fullFrame
                if (bmp == null || bmp.width != strideWidth) {
                    bmp?.recycle()
                    bmp = Bitmap.createBitmap(strideWidth, bufferHeight, Bitmap.Config.ARGB_8888)
                    fullFrame = bmp
                }
                // 最后一行可能不带填充,缓冲比整块位图短:直接拷会抛异常,copyStridedFrame 先垫等长的缓冲
                scratch = copyStridedFrame(bmp!!, plane.buffer, scratch)
                hasFrame = true
                // 限速或线程调度会延后消费，不能把复制位图的时刻记成帧时刻。
                frameTimestampNanos = image.timestamp
                frameGeometry = capturedGeometry
                _frames.value = uprightDisplayFrame(bmp, capturedGeometry, capturedGeometry.previewWidth(previewLimit), paint)
            }
            recordFrameFps()
        } finally {
            image.close()
        }
    }

    private fun recordFrameFps() {
        val nowMs = SystemClock.uptimeMillis()
        if (fpsWindowStartMs == 0L) {
            fpsWindowStartMs = nowMs
            fpsFrameCount = 1
            return
        }
        fpsFrameCount++
        val elapsedMs = nowMs - fpsWindowStartMs
        if (elapsedMs >= 1000L) {
            val fps = kotlin.math.round((fpsFrameCount * 1000.0 / elapsedMs) * 10.0) / 10.0
            currentFps = fps
            activeDisplayFps = fps
            fpsWindowStartMs = nowMs
            fpsFrameCount = 0
        }
    }

    /** 最新一帧的整幅 PNG;还没收到画面时返回 null。 */
    fun latestFramePng(): ByteArray? {
        val crop = latestFrameBitmap() ?: return null
        return try {
            ByteArrayOutputStream().also { crop.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        } finally {
            crop.recycle()
        }
    }

    /**
     * 最新一帧的紧凑 JPEG（先等比缩放到短边 ≤720 / 长边 ≤1280，再按 quality 65/55 压至目标 ≤90KB）；
     * 跳过高开销全分辨率 PNG 编解码，并在 finally 中严格回收所有临时 Bitmap。
     */
    fun latestFrameJpeg(
        quality: Int = DEFAULT_JPEG_QUALITY,
        maxBytes: Int = MAX_JPEG_BYTES,
        maxShortEdge: Int = MODEL_MAX_SHORT_EDGE,
        maxLongEdge: Int = MODEL_MAX_LONG_EDGE,
    ): ByteArray? {
        val crop = latestFrameBitmap() ?: return null
        var scaled: Bitmap? = null
        return try {
            val (tw, th) = FrameMath.computeScaledSize(crop.width, crop.height, maxShortEdge, maxLongEdge)
            val target = if (tw < crop.width || th < crop.height) {
                Bitmap.createScaledBitmap(crop, tw, th, true).also { scaled = it }
            } else crop
            val q0 = quality.coerceIn(50, 75)
            var bytes = ByteArrayOutputStream().also { target.compress(Bitmap.CompressFormat.JPEG, q0, it) }.toByteArray()
            if (bytes.size > maxBytes && q0 > 55) {
                bytes = ByteArrayOutputStream().also { target.compress(Bitmap.CompressFormat.JPEG, 55, it) }.toByteArray()
            }
            bytes
        } finally {
            scaled?.recycle()
            crop.recycle()
        }
    }

    /** 最新已发布帧的单调时钟纳秒时间戳。 */
    fun lastFrameAt(): Long? = synchronized(frameLock) {
        frameTimestampNanos.takeIf { !released && it > 0 }
    }

    /** 检查当前虚拟屏与底层接收缓冲区是否仍存活有效。 */
    fun isValid(): Boolean = !released && displayId > 0 && runCatching {
        displayManager.getDisplay(displayId) != null && shell.hasDisplay(displayId)
    }.getOrDefault(false)

    /** 判断最新帧是否为无效纯白/纯黑单色帧（零额外位图拷贝）。还没有收到帧时返回 null。 */
    fun isBlankFrame(): Boolean? = synchronized(frameLock) {
        val bmp = fullFrame
        if (released || !hasFrame || bmp == null) return@synchronized null
        val w = minOf(bmp.width, bufferWidth)
        val h = minOf(bmp.height, bufferHeight)
        if (w <= 1 || h <= 1) null else FrameMath.isBlankFrame(w, h, bmp::getPixel)
    }

    /** OCR 使用原始尺寸的画面副本，避免 PNG 编码和解码；调用方负责 recycle。 */
    fun latestFrameBitmap(): Bitmap? = synchronized(frameLock) {
        val bmp = fullFrame
        if (!hasFrame || bmp == null) null else uprightDisplayFrame(bmp, frameGeometry, paint = paint)
    }

    fun release() {
        if (released) return
        released = true
        currentFps = 0.0
        activeDisplayFps = 0.0
        runCatching { shell.releaseDisplay(displayId) }
        closeLocal()
        _frames.value = null
    }

    private fun closeLocal() {
        released = true
        currentFps = 0.0
        activeDisplayFps = 0.0
        runCatching { displayManager.unregisterDisplayListener(displayListener) }
        handler.removeCallbacks(process)
        // 在帧线程上收尾,避免与正在处理的帧并发
        handler.post {
            try {
                reader.close()
            } finally {
                synchronized(frameLock) {
                    fullFrame?.recycle()
                    fullFrame = null
                    scratch = null
                    hasFrame = false
                }
            }
        }
        thread.quitSafely()
    }

    companion object {
        private const val TAG = "AgentDisplay"
        /** 提升虚拟屏与悬浮窗实时预览帧率上限至 ~90fps (11ms)，在 144Hz 屏上实现丝滑低延迟控屏体验。 */
        private const val FRAME_INTERVAL_MS = 11L
        private const val IMAGE_READER_MAX_IMAGES = 4
        private const val DEFAULT_PREVIEW_LIMIT = 480
        private const val DEFAULT_JPEG_QUALITY = 65
        private const val MAX_JPEG_BYTES = 90 * 1024
        private const val MODEL_MAX_SHORT_EDGE = 720
        private const val MODEL_MAX_LONG_EDGE = 1280

        /** 最近一次采样的活跃 AI 虚拟屏实际输出帧率（供监控面板与审计脚本旁路读取）。 */
        @Volatile var activeDisplayFps: Double = 0.0
            internal set
    }
}
