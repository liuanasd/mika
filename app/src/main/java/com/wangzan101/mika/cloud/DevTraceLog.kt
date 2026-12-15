package com.wangzan101.mika.cloud

import android.content.Context
import android.util.Log
import com.wangzan101.mika.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Dev-only sanitized trace logger.
 * Writes identical redacted telemetry lines to both Android logcat and
 * `files/diagnostics/dev_trace.log` (capped at 256 KiB) so OEM ROMs that
 * silence Log.i (e.g. persist.sys.log.ctrl=no) remain 100% observable via ADB.
 */
internal object DevTraceLog {
    private const val MAX_BYTES = 256 * 1024L
    @Volatile private var traceFile: File? = null
    private val lock = Any()

    fun init(context: Context) {
        if (!BuildConfig.APPLICATION_ID.endsWith(".dev")) return
        val dir = File(context.applicationContext.filesDir, "diagnostics")
        dir.mkdirs()
        traceFile = File(dir, "dev_trace.log")
    }

    fun i(tag: String, msg: String) {
        if (!BuildConfig.APPLICATION_ID.endsWith(".dev")) return
        Log.i(tag, msg)
        val file = traceFile ?: return
        val ts = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val line = "$ts I/$tag: $msg\n"
        synchronized(lock) {
            runCatching {
                if (file.exists() && file.length() > MAX_BYTES) {
                    val tail = file.readText().takeLast(64 * 1024)
                    file.writeText(tail)
                }
                file.appendText(line)
            }
        }
    }
}
