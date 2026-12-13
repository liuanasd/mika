package com.wangzan101.mika.cloud

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.AtomicFile
import com.wangzan101.mika.BuildConfig
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** Only the most recent Dev plan. No identifiers, window titles, pixels, free-form
 * strings or timestamps. Capture admission never depends on diagnostic I/O. */
internal class V33DevPerception private constructor(private val app: Context) {
    enum class Root { UNCHECKED, MISSING, MISMATCH, HIDDEN, FOCUSED, EDITABLE, PRIVATE, EMPTY, OUTSIDE, OK }
    enum class Stage { INSPECT_RECHECK, POST_HARDWARE, POST_OCR, FRESH_READ }
    enum class Level { L1, L2, L3, DOWNGRADE_L3 }
    enum class ResearchPhase(val number: Int) { PLAN(1), CHECK(2), SUMMARIZE(3) }
    private val rows = ArrayDeque<String>()
    private var step = 0

    fun route(index: Int, route: String, gate: VisualGate, controls: Int, waits: Int) {
        val key = when (route) {
            "PROOF", "L1_GATE", "REFRESH", "NO_EFFECT", "STAGNANT", "L1_READY", "SPARSE" -> route
            else -> "UNAVAILABLE"
        }
        step = index.coerceIn(1, 2049)
        record("route=$key gate=$gate controls=" + controls.coerceIn(0, 80) + " waits=" + waits.coerceIn(0, 2))
    }

    fun capture(status: String) {
        val key = when (status) {
            "PROTECTED_SCREEN", "SECURE_WINDOW", "STOP_PRIVATE_SURFACE", "WINDOW_CHANGED",
            "CAPTURE_UNCERTAIN", "CAPTURE_UNAVAILABLE", "OCR_EMPTY", "OCR_UNAVAILABLE", "OK",
            "PROJECTION_REJECTED" -> status
            else -> "UNAVAILABLE"
        }
        record("capture_status=$key")
    }

    fun loading(reason: V36Loading.Reason, attempt: Int) {
        val event = "loading_wait=$reason attempt=$attempt delay_ms=" + V36Loading.WAIT_MS
        record(event)
        android.util.Log.i("MikaPerception", "step=$step $event")
    }

    fun resampled(attempt: Int, waited: Long) {
        val event = "loading_resample=$attempt waited_ms=${waited.coerceIn(0L, 60_000L)}"
        record(event)
        android.util.Log.i("MikaPerception", "step=$step $event")
    }

    fun stage(stage: Stage) = record("capture_stage=$stage")
    fun bottom(result: V33SystemOverlap.Bottom) = record("bottom=$result")
    fun triplet(result: V33SystemOverlap.Triplet) = record("triplet=$result")
    fun eventCheck(check: com.wangzan101.mika.cap.phone.a11y.VisualWindowEvents.Check) =
        record("window_events=$check")
    fun eventSource(meta: com.wangzan101.mika.cap.phone.a11y.VisualWindowEvents.Diagnostic) =
        record("window_type=${meta.type} own_island=${meta.island} cropped_bar=${meta.bar} " +
            "change_types=${meta.changes} target_event=${meta.target}")

    fun detail(detail: CaptureDetail) = record("capture_detail=$detail")
    fun level(level: Level) = record("level=$level")
    fun research(phase: ResearchPhase) = record("research_phase=${phase.number}")
    fun projection(width: Int, height: Int, bytes: Int, removed: Int) =
        record("jpeg_width=$width jpeg_height=$height jpeg_bytes=$bytes metadata_removed=$removed")
    fun overlap(shape: V33SystemOverlap.Shape, layer: V33SystemOverlap.Layer, owner: V33SystemOverlap.Owner,
                touch: V33SystemOverlap.Touch, exclusive: Boolean, passive: Boolean, covered: Boolean,
                trust: V33SystemOverlap.Trust, role: V33SystemOverlap.BarRole, root: Root,
                height: Boolean, rectangle: Boolean, decision: V33SystemOverlap.Decision) =
        record("layer=$layer owner=$owner touch=$touch exclusive=$exclusive passive=$passive covered=$covered " +
            "edge=" + shape.edge + " span=" + shape.span + " depth=" + shape.depth +
            " authority=$trust role=$role root=$root heightProof=$height rectangle=$rectangle decision=$decision")

    private fun record(event: String) = synchronized(Companion) {
        if (latest !== this) return@synchronized
        if (rows.size >= 64) rows.removeFirst()
        rows.addLast("step=$step $event")
        writes.trySend(app to rows.joinToString(separator = "\n", postfix = "\n"))
        Unit
    }

    companion object {
        /** Dev-only fault injection for a single unavailable image transport. A zero-byte
         * marker in the app's own cache expires in two minutes. No image, task, token,
         * destination, result or action can be selected by the marker. */
        fun withImageOutageProbe(context: Context, http: OkHttpClient): OkHttpClient {
            if (!BuildConfig.DEBUG || BuildConfig.APPLICATION_ID != "com.wangzan101.mika.dev" ||
                context.packageName != BuildConfig.APPLICATION_ID) return http
            val marker = File(context.cacheDir, "qa-image-offline-once")
            return http.newBuilder().addInterceptor { chain ->
                val request = chain.request()
                if (request.url.encodedPath != "/api/v1/agent/step" || request.header("X-Mika-Perception") != "L2" ||
                    !marker.isFile || marker.length() != 0L ||
                    System.currentTimeMillis() - marker.lastModified() !in 0L..120_000L || !marker.delete()) {
                    return@addInterceptor chain.proceed(request)
                }
                android.util.Log.i("MikaPerception", "qa_image_outage=LOCAL_PRE_SEND")
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(409).message("Image transport unavailable")
                    .header("Content-Type", "application/json")
                    .body("""{"code":"OCR_NEEDED"}""".toResponseBody()).build()
            }.build()
        }

        private var latest: V33DevPerception? = null
        @Synchronized fun start(context: Context): V33DevPerception? {
            if (!BuildConfig.APPLICATION_ID.endsWith(".dev") || context.packageName != BuildConfig.APPLICATION_ID ||
                context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return null
            return V33DevPerception(context.applicationContext).also {
                latest = it
                it.record("event=START")
            }
        }

        // One writer, one pending snapshot. Never block foreground, hold a device
        // frame, or read an existing (possibly stale) log back into the process.
        private val writes by lazy {
            Channel<Pair<Context, String>>(Channel.CONFLATED).also { channel ->
                CoroutineScope(Dispatchers.IO).launch {
                    for ((context, text) in channel) {
                        try {
                            val file = AtomicFile(File(context.noBackupFilesDir, "mika-v33-diag.txt"))
                            val out = file.startWrite()
                            try {
                                out.write(text.toByteArray(Charsets.US_ASCII))
                                file.finishWrite(out)
                            } catch (_: Exception) { file.failWrite(out) }
                        } catch (_: Exception) { /* Best effort; do not log platform exceptions. */ }
                    }
                }
            }
        }
    }
}
