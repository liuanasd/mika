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
                    if(ocrBusy.get()) return@withContext Issued("OCR_UNAVAILABLE")
                    // Older callbacks do not report secure *window* status. Never export their pixels;
                    // for OCR require independent visible app metadata and reject uniform or ambiguous captures.
                    if(Build.VERSION.SDK_INT<34 && b.controls.size<2) return@withContext Issued(uncertain(CaptureDetail.LEGACY_NO_CONTROL_PROOF))
                    val dims=V33VisualPolicy.size(b.area.width(),b.area.height())
                        ?: return@withContext Issued(uncertain(CaptureDetail.INVALID_PROJECTION_SIZE))
                    lastRequest=SystemClock.elapsedRealtime()
                    stage=V33DevPerception.Stage.POST_HARDWARE
                    val shot=native(service,b,dims,leaseValid)
                    val frame=shot.bitmap ?: return@withContext Issued(diagnostic(shot.status,shot.detail),detail=shot.detail)
                    try {
                        if(uniform(frame)) return@withContext Issued(uncertain(CaptureDetail.UNIFORM_BITMAP),detail=CaptureDetail.UNIFORM_BITMAP)
                        val recognized = try {
                            // PhoneOcr takes sole ownership of this copy until both bundled native models finish.
                            withTimeoutOrNull(7_000L) {
                                val input=frame.copy(Bitmap.Config.ARGB_8888,false)
                                    ?: throw V33VisualWindow.Refusal("OCR_UNAVAILABLE")
                                if(!ocrBusy.compareAndSet(false,true)) {
                                    input.recycle()
                                    throw V33VisualWindow.Refusal("OCR_UNAVAILABLE")
                                }
                                PhoneOcr.read(input,onReleased={ocrBusy.set(false)})
                            } ?: emptyList()
                        } catch(e:CancellationException){ throw e }
                        catch(_:Exception){ emptyList() }  // v4.4 C08-1: OCR is optional, never a vision prerequisite
                        val refs=ArrayList<Line>()
                        val keep=ArrayList<Pair<Rect,String>>()
                        if(recognized.size>320) return@withContext Issued(uncertain(CaptureDetail.OCR_INPUT_LIMIT))
                        // Native Chinese and Latin recognizers finish independently. Deterministic reading
                        // order makes action references and explicit fresh-preview comparison repeatable.
                        val privateLines = recognized.filter { V33VisualPolicy.privateText(it.text.trim()) }
                        if(privateLines.isNotEmpty()) {
                            val soft = privateLines.all { PlanPrivacy.surfaceClass(it.text.trim()) == "OTHER" }
                            return@withContext Issued("STOP_PRIVATE_SURFACE", detail = if (soft) CaptureDetail.PRIVATE_SOFT else null)
                        }
                        val readingOrder=recognized.sortedWith(compareBy(
                            { it.bounds.getOrNull(1) ?: Int.MAX_VALUE }, { it.bounds.getOrNull(0) ?: Int.MAX_VALUE },
                            { it.bounds.getOrNull(3) ?: Int.MAX_VALUE }, { it.bounds.getOrNull(2) ?: Int.MAX_VALUE },
                            { it.text }))
                        for(line in readingOrder) {
                            val txt=line.text.trim()
                            if(!V33VisualPolicy.eligibleLabel(txt) || line.bounds.size!=4) continue
                            val local=fromOcr(line.bounds,frame.width,frame.height) ?: continue
                            val actual=position(local,b.area,frame.width,frame.height)
                            if(b.masks.any { Rect.intersects(it,actual) }) continue
                            val same=b.controls.any { ctrl ->
                                V33VisualPolicy.folded(ctrl.label)==V33VisualPolicy.folded(txt) &&
                                    ctrl.rect.contains(actual.centerX(),actual.centerY()) &&
                                    overlap(actual,ctrl.rect)>=0.8
                            }
                            // Sparse/visual-only surfaces may admit ordinary UI vocabulary or unit measurements.
                            // Unwitnessed names, messages and illustrative imagery are not externalized.
                            if(!same && !V33VisualPolicy.publicToken(txt)) continue
                            if(refs.any { V33VisualPolicy.folded(it.text)==V33VisualPolicy.folded(txt) &&
                                        overlap(actual,it.bounds)>0.7 }) continue
                            refs.add(Line(txt,actual))
                            // Re-typeset only independently accepted labels; never crop pixels from
                            // behind a glyph, where an avatar or other private image may be present.
                            if(V33VisualPolicy.publicToken(txt) || same && txt.length<=40) keep.add(local to txt)
                            if(refs.size>V33VisualPolicy.MAX_LINES) return@withContext Issued(uncertain(CaptureDetail.OCR_OUTPUT_LIMIT))
                        }
                        // Only per-window captures can prove a non-secure icon canvas. A gesture
                        // rebind re-runs the same local test but does not encode or send a JPEG.
                        val glyphs=if(Build.VERSION.SDK_INT>=34 && (wantImage || rebindIcons)) {
                            V36Glyphs.detect(frame.width,frame.height) { y,row ->
                                frame.getPixels(row,0,frame.width,0,y,frame.width,1)
                            }.filter { glyph ->
                                val (x,y,w,h)=glyph.box
                                val actual=position(Rect(x,y,x+w,y+h),b.area,frame.width,frame.height)
                                if(!b.area.contains(actual) || b.masks.any { Rect.intersects(it,actual) } ||
                                    refs.any { Rect.intersects(it.bounds,actual) } ||
                                    refs.size>=V33VisualPolicy.MAX_LINES) false
                                else {
                                    // Always append after OCR so dropping icon-only refs for a
                                    // text retry cannot renumber the original observation.
                                    refs.add(Line("",actual,glyph))
                                    true
                                }
                            }
                        } else emptyList()
                        stage=V33DevPerception.Stage.POST_OCR
                        val recovered=V33VisualWindow.inspect(service,b.pkg,b.id,requested,leaseValid,
                            audit=audit,baseGeneration=b.generation)
                        b.compare(recovered)?.let { detail ->
                            return@withContext Issued(diagnostic("WINDOW_CHANGED",detail),detail=detail)
                        }
                        // A loading percentage is not a control. Keep just the local boolean;
                        // neither private labels nor the original pixels are made more permissive.
                        val loading = recognized.any { V36Loading.isProgress(it.text) }
                        // v4.4 C08-1: OCR empty/unavailable no longer blocks multimodal vision. A
                        // non-private surface still gets a bounded (<=80 KiB) privacy-safe frame
                        // (white re-typeset canvas, never raw private pixels) for the cloud model.
                        val route = decideVisionRoute(isSecureOrPrivate = false,
                            ocrSucceeded = recognized.isNotEmpty(), ocrLineCount = recognized.size)
                        val safeFrameAllowed = route.action == VisionRouteAction.ALLOW_MULTIMODAL_SAFE_FRAME && !rebindIcons
                        val jpeg=if(wantImage && Build.VERSION.SDK_INT>=34 && (keep.isNotEmpty() || glyphs.isNotEmpty() || safeFrameAllowed))
                            project(frame.width,frame.height,keep,glyphs,audit,route.maxBytes) else null
                        if(refs.isEmpty() && jpeg==null) return@withContext Issued(diagnostic("OCR_EMPTY",
                            if(recognized.isEmpty()) CaptureDetail.NO_RECOGNITION else CaptureDetail.NO_ALLOWED_LINES),
                            loadingHint=loading)
                        // No image means no icon authority (except the gesture's local rebind).
                        if(jpeg==null && !rebindIcons) refs.removeAll { it.glyph!=null }
                        if(refs.isEmpty() && jpeg==null) return@withContext Issued("OCR_EMPTY",loadingHint=loading)
                        val result=Issued("OK",b,refs,jpeg,frame.width,frame.height,loadingHint=loading)
                        // Mark close ownership on cancellation while Dispatchers.Default returns the result.
                        pending=result
                        return@withContext result
                    } finally { frame.recycle() }
                } catch(e:CancellationException){ throw e }
                catch(e:V33VisualWindow.Refusal){ Issued(diagnostic(e.code,e.detail),detail=e.detail) }
                catch(_:SecurityException){ Issued(diagnostic("CAPTURE_UNAVAILABLE", CaptureDetail.ACCESS_DENIED)) }
                catch(_:Exception){ Issued(uncertain(CaptureDetail.CAPTURE_FAILURE)) }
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
                            if(!live()) return@use Shot("WINDOW_CHANGED",detail=CaptureDetail.CALLBACK_EXPIRED)
                            if(!b.same(V33VisualWindow.inspect(s,b.pkg,b.id,b.requestedCrop,lease)))
                                return@use Shot("WINDOW_CHANGED",detail=CaptureDetail.FRAME_MISMATCH)
                            if(!live()) return@use Shot("WINDOW_CHANGED",detail=CaptureDetail.CALLBACK_EXPIRED)
                            val hw=Bitmap.wrapHardwareBuffer(buf,snap.colorSpace) ?: return@use Shot("CAPTURE_UNCERTAIN",detail=CaptureDetail.BUFFER_UNSUPPORTED)
                            try {
                                val coord=when {
                                    Build.VERSION.SDK_INT>=34 && hw.width==b.win.width() && hw.height==b.win.height() -> b.win
                                    hw.width==b.display.width() && hw.height==b.display.height() -> b.display
                                    else -> return@use Shot("CAPTURE_UNCERTAIN",detail=CaptureDetail.BUFFER_SHAPE)
                                }
                                if(!coord.contains(b.area))
                                    return@use Shot("CAPTURE_UNCERTAIN",detail=CaptureDetail.BUFFER_CROP)
                                if(hw.width.toLong()*hw.height>16_777_216L)
                                    return@use Shot("CAPTURE_UNCERTAIN",detail=CaptureDetail.BUFFER_LIMIT)
                                val sx=b.area.left-coord.left
                                val sy=b.area.top-coord.top
                                val part=Bitmap.createBitmap(hw,sx,sy,b.area.width(),b.area.height())
                                try {
                                    val soft=part.copy(Bitmap.Config.ARGB_8888,false) ?: return@use Shot("CAPTURE_UNCERTAIN",detail=CaptureDetail.BUFFER_COPY)
                                    try {
                                        val projected=Bitmap.createBitmap(dims.first,dims.second,Bitmap.Config.ARGB_8888)
                                        try {
                                            val canvas=Canvas(projected)
                                            canvas.drawBitmap(soft,null,Rect(0,0,projected.width,projected.height),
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
                                } finally { if(part!==hw) part.recycle() }
                            } finally { hw.recycle() }
                        }
                    } catch(e:V33VisualWindow.Refusal){Shot(e.code,detail=e.detail)}
                      catch(_:Exception){Shot("CAPTURE_UNCERTAIN",detail=CaptureDetail.CALLBACK_FAILURE)}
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
    private fun uniform(b:Bitmap):Boolean {
        var lo=255; var hi=0
        // A sparse icon can lie entirely between the old 32x32 sample points.
        val row=IntArray(b.width)
        try {
            for(y in 0 until b.height step 4) {
                b.getPixels(row,0,b.width,0,y,b.width,1)
                for(x in row.indices step 4) {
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
                        audit:V33DevPerception?,maxBytes:Int=V33VisualPolicy.MAX_BYTES):ByteArray? {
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
                p.strokeWidth=max(2f,minOf(w,h)*.12f)
                c.save()
                c.clipRect(x,y,x+w,y+h)
                for(line in V36Glyphs.strokes(mark.shape,w,h,p.strokeWidth/2))
                    c.drawLine(x+line.x,y+line.y,x+line.endX,y+line.endY,p)
                c.restore()
            }
            val encoded = VisualJpeg.encodeBounded(out, maxBytes) ?: return null
            audit?.projection(width, height, encoded.size, 0)
            return encoded
        } finally { out.recycle() }
    }
}

/** v4.4 C08-1: OCR is an optional collaborator, never a prerequisite for multimodal
 * vision. Only a secure/private surface blocks; OCR failure or zero lines still
 * admits a bounded privacy-safe frame for the cloud multimodal model. */
internal enum class VisionRouteAction { ALLOW_MULTIMODAL_SAFE_FRAME, BLOCK_PRIVATE_SURFACE }

internal data class VisionRouteDecision(
    val action: VisionRouteAction,
    val ocrAttached: Boolean,
    val maxBytes: Int = 81_920,
)

internal fun decideVisionRoute(
    isSecureOrPrivate: Boolean,
    ocrSucceeded: Boolean,
    ocrLineCount: Int,
): VisionRouteDecision {
    if (isSecureOrPrivate) {
        return VisionRouteDecision(VisionRouteAction.BLOCK_PRIVATE_SURFACE, ocrAttached = false)
    }
    return VisionRouteDecision(
        action = VisionRouteAction.ALLOW_MULTIMODAL_SAFE_FRAME,
        ocrAttached = ocrSucceeded && ocrLineCount > 0,
        maxBytes = 81_920,
    )
}
