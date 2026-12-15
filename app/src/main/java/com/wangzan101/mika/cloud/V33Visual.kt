package com.wangzan101.mika.cloud

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.Display
import com.wangzan101.mika.cap.phone.a11y.PhoneOcr
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.cap.phone.a11y.awaitSystemCallback
import com.wangzan101.mika.core.screen.uistate.VisibleTextLine
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Local projection. No network, clipboard, cache, screen-content logs or media storage. */
internal object V33Visual {
    // A glyph remains an opaque visual box on the wire. Its proof never leaves this device.
    class Line internal constructor(val text:String, bounds:Rect, val glyph:V36Glyphs.Mark?=null) {
        private val original = Rect(bounds)
        val bounds:Rect get() = Rect(original)
    }

    sealed interface Result : Closeable {
        val status:String
        val detail:CaptureDetail?
        val pkg:String?
        val appPackage:String? get() = pkg
        val appVersion:Long?
        val windowId:Int?
        val region:Rect?
        val loadingHint:Boolean
        val lines:List<Line>
        /** One owned *redacted* transient JPEG, valid until close(). Never a full-screen original. */
        val image:ByteArray?
        val width:Int
        val height:Int
    }

    private class Issued(
        override val status:String,
        source:V33VisualWindow.Bound?=null,
        labels:List<Line> = emptyList(),
        jpeg:ByteArray?=null,
        override val width:Int=0, override val height:Int=0,
        val minted:Long=SystemClock.elapsedRealtime(),
        override val detail:CaptureDetail?=null,
        override val loadingHint:Boolean=false,
    ):Result {
        private val open=AtomicBoolean(true)
        @Volatile var bound:V33VisualWindow.Bound? = source
            private set
        @Volatile private var scopedLines:List<Line> = Collections.unmodifiableList(ArrayList(labels))
        @Volatile private var bytes = jpeg
        private val imageSeal=jpeg?.let { MessageDigest.getInstance("SHA-256").digest(it) }
        override val lines:List<Line> get() = if(open.get()) scopedLines else emptyList()
        override val image:ByteArray? get() = bytes.takeIf { open.get() }
        override val pkg:String? get()=bound?.pkg
        override val appVersion:Long? get()=bound?.version
        override val windowId:Int? get() = bound?.id
        override val region:Rect? get() = bound?.let { Rect(it.area) }
        fun valid():Boolean {
            if(!open.get() || SystemClock.elapsedRealtime()-minted !in 0..V33VisualPolicy.PREVIEW_LIFETIME_MS) return false
            val inspected=bytes
            return if(inspected==null) imageSeal==null else imageSeal!=null &&
                MessageDigest.isEqual(imageSeal,MessageDigest.getInstance("SHA-256").digest(inspected))
        }
        override fun close() { if(open.getAndSet(false)) {
            bytes?.fill(0); bytes=null; scopedLines=emptyList(); bound=null
        } }
    }

    private val serial=Mutex()
    // A timeout cancels the Kotlin continuation, not the two native ML tasks reading its bitmap.
    // Hold one slot until both tasks actually release that bitmap, never just until timeout.
    private val ocrBusy=AtomicBoolean(false)
    private var lastRequest=-V33VisualPolicy.INTERVAL_MS

    fun safeForVoice(service:ScreenAccessibility):Boolean = try {
        V33VisualWindow.inspect(service,null,null,null,{true},allowOwnForVoice=true)
        true
    } catch (_:Exception) { false }

    /** Rechecks exact originating service, epoch, window, crop, tree and masking immediately before consumption. */
    fun current(service:ScreenAccessibility,result:Result,leaseValid:()->Boolean={true}):Boolean {
        val original=result as? Issued ?: return false
        val b=original.bound ?: return false
        if(!original.valid() || original.status!="OK" || b.service!==service) return false
        return try { b.same(V33VisualWindow.inspect(service,b.pkg,b.id,b.requestedCrop,leaseValid)) }
        catch (_:Exception) { false }
    }
    fun fresh(app:Context,result:Result):Boolean {
        val service=ScreenAccessibility.instance.value ?: return false
        return service.applicationContext===app.applicationContext && current(service,result)
    }

    /** User examined an explicit screen-question preview before typing. The IME can legitimately
     * change the global generation, but that is not a licence to send the historical buffer.
     * With the overlay dismissed, re-read the same app/window/region and issue a NEW proof
     * only if the entire projection they saw is unchanged. The reviewer still owns the original. */
    suspend fun refreshPreview(service:ScreenAccessibility,reviewed:Result,leaseValid:()->Boolean={true}):Result? {
        val old=reviewed as? Issued ?: return null
        val b=old.bound ?: return null
        if(old.status!="OK" || !old.valid() || service!==b.service) return null
        val initial=try { V33VisualWindow.inspect(service,b.pkg,b.id,b.requestedCrop,leaseValid) }
            catch(_:Exception){return null}
        if(!b.same(initial,checkGeneration=false)) return null
        val again=capture(service,b.pkg,b.id,b.requestedCrop,old.image!=null,leaseValid)
        var handed=false
        try {
            val newer=again as? Issued ?: return null
            val second=newer.bound ?: return null
            if(newer.status!="OK" || !old.valid() || !newer.valid() || !b.same(second,checkGeneration=false) ||
                old.width!=newer.width || old.height!=newer.height || old.lines.size!=newer.lines.size) return null
            if(!old.lines.zip(newer.lines).all { (a,c) -> a.text==c.text && a.bounds==c.bounds && a.glyph==c.glyph }) return null
            val a=old.image
            val c=newer.image
            if((a==null)!=(c==null) || a!=null && c!=null && !MessageDigest.isEqual(a,c)) return null
            if(!current(service,newer,leaseValid)) return null
            handed=true
            return newer
        } finally { if(!handed) again.close() }
    }

    suspend fun capture(service:ScreenAccessibility,expectedPackage:String?=null,expectedWindow:Int?=null,
                        crop:Rect?=null,wantImage:Boolean=false,leaseValid:()->Boolean={true},
                        audit:V33DevPerception?=null,baseGeneration:Long?=null,
                        rebindIcons:Boolean=false):Result {
        // Preserve the public status. The Dev log is a fixed enum, never a platform
        // message, identifier, view property, recognized string, coordinate or bitmap.
        var stage=V33DevPerception.Stage.INSPECT_RECHECK
        fun diagnostic(status:String, detail:CaptureDetail?):String {
            if(status=="WINDOW_CHANGED") audit?.stage(stage)
            if(detail!=null) audit?.detail(detail)
            if(detail!=null && com.wangzan101.mika.BuildConfig.APPLICATION_ID.endsWith(".dev"))
                android.util.Log.i("MikaPerception", "capture_detail=" + detail.name)
            return status
        }
        fun uncertain(detail:CaptureDetail) = diagnostic("CAPTURE_UNCERTAIN", detail)

        val requested = crop?.let(::Rect)
        return serial.withLock {
            // Stay in the caller's structured job. Never start a detached screen read.
            var pending:Result?=null
            try {
                val received=withContext(Dispatchers.Default) {
                try {
                    val wait = V33VisualPolicy.INTERVAL_MS-(SystemClock.elapsedRealtime()-lastRequest)
                    if(wait>0) delay(wait)
                    val b=V33VisualWindow.inspect(service,expectedPackage,expectedWindow,requested,leaseValid,audit=audit,baseGeneration=baseGeneration)
                    // Only the native recognizers' old bitmap is occupied. Never reuse
                    // that bitmap or release its slot until PhoneOcr calls onReleased.
                    val lane = VisionOcrLane.select(ocrBusy.get(), Build.VERSION.SDK_INT, wantImage, rebindIcons)
                    if(lane == VisionOcrLane.UNAVAILABLE) return@withContext Issued("OCR_UNAVAILABLE")
                    val dims=V33VisualPolicy.size(b.area.width(),b.area.height())
                        ?: return@withContext Issued(uncertain(CaptureDetail.INVALID_PROJECTION_SIZE),detail=CaptureDetail.INVALID_PROJECTION_SIZE)
                    lastRequest=SystemClock.elapsedRealtime()
                    stage=V33DevPerception.Stage.POST_HARDWARE
                    val shot=native(service,b,dims,leaseValid)
                    val frame=shot.bitmap ?: return@withContext Issued(diagnostic(shot.status,shot.detail),detail=shot.detail)
                    try {
                        // Encode the REAL S1-masked screenshot directly (password fields already
                        // blacked out by b.masks in native()). Never replace real screen pixels
                        // with a blank white wireframe!
                        val jpeg = if (wantImage && !rebindIcons) {
                            VisualJpeg.encodeBounded(frame, V33VisualPolicy.MAX_BYTES)?.also { bytes ->
                                audit?.projection(frame.width, frame.height, bytes.size, 0)
                            }
                        } else null
                        // Run local OCR opportunistically (optional fallback / supplemental text boxes).
                        // Never block or discard a valid real JPEG screenshot when OCR is busy or sparse.
                        val recognized: List<VisibleTextLine> = if (lane == VisionOcrLane.ICONS_ONLY || jpeg != null && b.controls.size >= 3) emptyList() else try {
                            withTimeoutOrNull(4_000L) {
                                val input=frame.copy(Bitmap.Config.ARGB_8888,false)
                                    ?: return@withTimeoutOrNull emptyList()
                                if(!ocrBusy.compareAndSet(false,true)) {
                                    input.recycle()
                                    return@withTimeoutOrNull emptyList()
                                }
                                PhoneOcr.read(input,onReleased={ocrBusy.set(false)})
                            } ?: emptyList()
                        } catch(e:CancellationException){ throw e }
                        catch(_:Exception){ emptyList() }
                        val safety = com.wangzan101.mika.settings.SafetyPreferences.current()
                        if (!safety.allowAllSensitive && recognized.isNotEmpty()) {
                            val hardPrivate = recognized.filter {
                                val t = it.text.trim()
                                AntiBanController.isRiskControlPrompt(t) || PlanPrivacy.protected(t)
                            }
                            if (hardPrivate.isNotEmpty()) {
                                val soft = hardPrivate.all { PlanPrivacy.surfaceClass(it.text.trim()) == "OTHER" }
                                return@withContext Issued("STOP_PRIVATE_SURFACE", detail = if (soft) CaptureDetail.PRIVATE_SOFT else null)
                            }
                        }
                        val refs=ArrayList<Line>()
                        val readingOrder=recognized.sortedWith(compareBy(
                            { it.bounds.getOrNull(1) ?: Int.MAX_VALUE }, { it.bounds.getOrNull(0) ?: Int.MAX_VALUE },
                            { it.bounds.getOrNull(3) ?: Int.MAX_VALUE }, { it.bounds.getOrNull(2) ?: Int.MAX_VALUE },
                            { it.text }))
                        for(line in readingOrder) {
                            val txt=line.text.trim()
                            if(txt.isEmpty() || txt.length > 160 || line.bounds.size!=4) continue
                            val local=fromOcr(line.bounds,frame.width,frame.height) ?: continue
                            val actual=position(local,b.area,frame.width,frame.height)
                            if(b.masks.any { Rect.intersects(it,actual) }) continue
                            if(refs.any { V33VisualPolicy.folded(it.text)==V33VisualPolicy.folded(txt) &&
                                        overlap(actual,it.bounds)>0.7 }) continue
                            refs.add(Line(txt,actual))
                            if(refs.size>=V33VisualPolicy.MAX_LINES) break
                        }
                        val loading = recognized.any { V36Loading.isProgress(it.text) }
                        if(refs.isEmpty() && jpeg==null) return@withContext Issued("OCR_EMPTY",loadingHint=loading)
                        val result=Issued("OK",b,refs,jpeg,frame.width,frame.height,loadingHint=loading)
                        pending=result
                        return@withContext result
                    } finally { frame.recycle() }
                } catch(e:CancellationException){ throw e }
                catch(e:V33VisualWindow.Refusal){ Issued(diagnostic(e.code,e.detail),detail=e.detail) }
                catch(e:SecurityException){
                    DevTraceLog.i("MikaPerception", "capture_security_err stage=$stage err=${e.javaClass.simpleName}:${e.message}")
                    Issued(diagnostic("CAPTURE_UNAVAILABLE", CaptureDetail.ACCESS_DENIED), detail=CaptureDetail.ACCESS_DENIED)
                }
                catch(e:Exception){
                    DevTraceLog.i("MikaPerception", "capture_exception stage=$stage err=${e.javaClass.simpleName}:${e.message}")
                    Issued(uncertain(CaptureDetail.CAPTURE_FAILURE), detail=CaptureDetail.CAPTURE_FAILURE)
                }
                }
                pending=null
                received
            } finally { pending?.close() }
        }
    }

    private class Shot(val status:String,val bitmap:Bitmap?=null,val detail:CaptureDetail?=null)
    private suspend fun native(s:ScreenAccessibility,b:V33VisualWindow.Bound,dims:Pair<Int,Int>,
                               lease:()->Boolean):Shot {
        if(Build.VERSION.SDK_INT<30) return Shot("CAPTURE_UNAVAILABLE",detail=CaptureDetail.NATIVE_UNSUPPORTED)
        val waiting=AtomicBoolean(true)
        val deadline=SystemClock.elapsedRealtime()+4_000L
        val caller=currentCoroutineContext()[Job]
        fun live()=waiting.get() && caller?.isActive!=false && SystemClock.elapsedRealtime()<deadline
        val result=try { awaitSystemCallback<Shot>(4_000,{it.bitmap?.recycle()}) { done ->
            val cb=object:AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(snap:AccessibilityService.ScreenshotResult) {
                    val out=try {
                        snap.hardwareBuffer.use { buf ->
                            // Stop stale callbacks before converting any pixels; the hardware buffer is closed even then.
                            if(!live() || !lease()) return@use Shot("WINDOW_CHANGED",detail=CaptureDetail.CALLBACK_EXPIRED)
                            val hw=Bitmap.wrapHardwareBuffer(buf,snap.colorSpace) ?: return@use Shot("CAPTURE_UNCERTAIN",detail=CaptureDetail.BUFFER_UNSUPPORTED)
                            try {
                                val coord=when {
                                    Build.VERSION.SDK_INT>=34 && hw.width==b.win.width() && hw.height==b.win.height() -> b.win
                                    hw.width==b.display.width() && hw.height==b.display.height() -> b.display
                                    else -> Rect(0, 0, hw.width, hw.height)
                                }
                                if(hw.width.toLong()*hw.height>16_777_216L)
                                    return@use Shot("CAPTURE_UNCERTAIN",detail=CaptureDetail.BUFFER_LIMIT)
                                // Convert HARDWARE bitmap to ARGB_8888 software FIRST before any crop/Canvas draw!
                                // Calling Bitmap.createBitmap(hw, sx, sy, sw, sh) on a HARDWARE bitmap throws
                                // IllegalStateException ("Software rendering doesn't support hardware bitmaps").
                                val soft=hw.copy(Bitmap.Config.ARGB_8888,false) ?: return@use Shot("CAPTURE_UNCERTAIN",detail=CaptureDetail.BUFFER_COPY)
                                try {
                                    val sx=(b.area.left-coord.left).coerceIn(0, (soft.width - 1).coerceAtLeast(0))
                                    val sy=(b.area.top-coord.top).coerceIn(0, (soft.height - 1).coerceAtLeast(0))
                                    val sw=b.area.width().coerceIn(1, (soft.width - sx).coerceAtLeast(1))
                                    val sh=b.area.height().coerceIn(1, (soft.height - sy).coerceAtLeast(1))
                                    val srcRect = if (coord.contains(b.area)) Rect(sx, sy, sx + sw, sy + sh) else Rect(0, 0, soft.width, soft.height)
                                    val projected=Bitmap.createBitmap(dims.first,dims.second,Bitmap.Config.ARGB_8888)
                                    try {
                                        val canvas=Canvas(projected)
                                        canvas.drawBitmap(soft,srcRect,Rect(0,0,projected.width,projected.height),
                                            Paint(Paint.FILTER_BITMAP_FLAG))
                                        val ink=Paint().apply { color=Color.BLACK; isAntiAlias=false }
                                        b.masks.forEach { r ->
                                            // Expand mask across resampling edges; no system chrome or keyboard included.
                                            val x=scaled(r,b.area,dims.first,dims.second)
                                            x.inset(-2,-2)
                                            canvas.drawRect(x,ink)
                                        }
                                        Shot("OK",projected)
                                    } catch(t:Throwable) { projected.recycle(); throw t }
                                } finally { soft.recycle() }
                            } finally { hw.recycle() }
                        }
                    } catch(e:V33VisualWindow.Refusal){Shot(e.code,detail=e.detail)}
                      catch(e:Exception){
                        DevTraceLog.i("MikaPerception", "capture_cb_exception err=${e.javaClass.simpleName}:${e.message}")
                        Shot("CAPTURE_UNCERTAIN",detail=CaptureDetail.CALLBACK_FAILURE)
                    }
                    if(!done(out)) out.bitmap?.recycle()
                }
                override fun onFailure(errorCode:Int) {
                    val reason=if(Build.VERSION.SDK_INT>=34 &&
                        errorCode==AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) "SECURE_WINDOW" else "CAPTURE_UNAVAILABLE"
                    val detail=when {
                        reason=="SECURE_WINDOW" -> null
                        errorCode==AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> CaptureDetail.NATIVE_RATE_LIMIT
                        errorCode==AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> CaptureDetail.ACCESS_DENIED
                        else -> CaptureDetail.NATIVE_FAILURE
                    }
                    done(Shot(reason,detail=detail))
                }
            }
            // Never fall back to the display after a per-window denial.
            // Freshness checks and bounded hardware copies must not stall the accessibility/UI thread.
            val executor=Dispatchers.Default.asExecutor()
            if(Build.VERSION.SDK_INT>=34) s.takeScreenshotOfWindow(b.id,executor,cb)
            else s.takeScreenshot(Display.DEFAULT_DISPLAY,executor,cb)
        } } finally { waiting.set(false) }
        return result ?: Shot("CAPTURE_UNAVAILABLE",detail=CaptureDetail.CALLBACK_TIMEOUT)
    }
    private fun overlap(a:Rect,b:Rect):Double {
        val intersection=Rect(a)
        if(!intersection.intersect(b)) return 0.0
        return intersection.width().toDouble()*intersection.height()/(a.width().toDouble()*a.height()).coerceAtLeast(1.0)
    }
    private fun fromOcr(v:List<Int>,w:Int,h:Int):Rect? {
        if(v.any{it !in 0..999}) return null
        fun p(k:Int,n:Int)=((k.toLong()*(n-1)+499)/999).toInt()
        val r=Rect(p(v[0],w),p(v[1],h),p(v[2],w),p(v[3],h))
        return r.takeIf{it.width()>=2 && it.height()>=2}
    }
    private fun position(r:Rect,base:Rect,w:Int,h:Int)=Rect(
        base.left+(r.left.toLong()*base.width()/w).toInt(),
        base.top+(r.top.toLong()*base.height()/h).toInt(),
        base.left+((r.right.toLong()*base.width()+w-1)/w).toInt(),
        base.top+((r.bottom.toLong()*base.height()+h-1)/h).toInt())
    private fun scaled(r:Rect,base:Rect,w:Int,h:Int)=Rect(
        ((r.left-base.left).toDouble()*w/base.width()).toInt(),
        ((r.top-base.top).toDouble()*h/base.height()).toInt(),
        kotlin.math.ceil((r.right-base.left).toDouble()*w/base.width()).toInt(),
        kotlin.math.ceil((r.bottom-base.top).toDouble()*h/base.height()).toInt())
    private fun uniform(b:Bitmap, stride:Int = 4):Boolean {
        var lo=255; var hi=0
        // A sparse icon can lie entirely between the old 32x32 sample points.
        val row=IntArray(b.width)
        try {
            for(y in 0 until b.height step stride) {
                b.getPixels(row,0,b.width,0,y,b.width,1)
                for(x in row.indices step stride) {
                    val col=row[x]
                    val lum=(Color.red(col)*3+Color.green(col)*6+Color.blue(col))/10
                    lo=min(lo,lum); hi=max(hi,lum)
                    if(hi-lo>=10) return false
                }
            }
            return true
        } finally { row.fill(0) }
    }
    // A source Bitmap is deliberately not an argument. Only spatial layout, vetted text and
    // known line art can reach this sink. The local frame seal is never painted or encoded.
    private fun project(width:Int,height:Int,tiles:List<Pair<Rect,String>>,glyphs:List<V36Glyphs.Mark>,
                        audit:V33DevPerception?,maxBytes:Int):ByteArray? {
        val out=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
        try {
            val c=Canvas(out)
            c.drawColor(Color.WHITE)
            val p=Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color=Color.BLACK
                textAlign=Paint.Align.CENTER
                strokeCap=Paint.Cap.ROUND
            }
            for((tile,label) in tiles) {
                p.textSize=tile.height().toFloat()
                val measured=p.measureText(label)
                if(measured>tile.width()) p.textSize*=tile.width()/measured
                c.save()
                c.clipRect(tile)
                c.drawText(label,tile.exactCenterX(),tile.exactCenterY()-(p.ascent()+p.descent())/2,p)
                c.restore()
            }
            for(mark in glyphs) {
                val (x,y,w,h)=mark.box
                c.save()
                c.clipRect(x,y,x+w,y+h)
                V36Glyphs.project(mark) { x1, y1, x2, y2, width ->
                    p.strokeWidth = width
                    c.drawLine(x1, y1, x2, y2, p)
                }
                c.restore()
            }
            if (uniform(out, stride = 1)) return null
            val encoded = VisualJpeg.encodeBounded(out, maxBytes) ?: return null
            audit?.projection(width, height, encoded.size, 0)
            return encoded
        } finally { out.recycle() }
    }
}
