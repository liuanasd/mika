package com.wangzan101.mika.telemetry

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.util.Log
import com.wangzan101.mika.core.run.record.ProcessExitLog
import com.wangzan101.mika.core.run.record.ProcessExitRecord
import java.io.File

/**
 * OriginOS / Android 11+ 杀后台与闪退自动取证采集器：
 * 启动时在 IO 线程采集 ActivityManager.getHistoricalProcessExitReasons()，去重落盘到
 * filesDir/diagnostics/process_exit_reasons.jsonl 并输出结构化诊断日志。
 */
object ProcessExitForensics {
    private const val TAG = "MikaExitForensics"
    private const val DIR_NAME = "diagnostics"
    private const val LOG_FILE = "process_exit_reasons.jsonl"
    private const val SEEN_FILE = "process_exit_seen.txt"
    private const val MAX_REASONS = 10

    fun collectAndPersist(context: Context): List<ProcessExitRecord> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return emptyList()
        val infos = runCatching {
            am.getHistoricalProcessExitReasons(context.packageName, 0, MAX_REASONS)
        }.getOrElse { e ->
            Log.w(TAG, "Failed to query historical process exit reasons: ${e.javaClass.simpleName}")
            return emptyList()
        }
        if (infos.isEmpty()) return emptyList()
        val records = infos.map { info ->
            ProcessExitRecord(
                pid = info.pid,
                processName = info.processName.orEmpty(),
                reasonCode = info.reason,
                reasonName = ProcessExitLog.reasonName(info.reason),
                status = info.status,
                importance = info.importance,
                pssKb = info.pss,
                rssKb = info.rss,
                timestampMs = info.timestamp,
                description = info.description.orEmpty().take(300),
            )
        }
        val dir = File(context.filesDir, DIR_NAME)
        val added = runCatching {
            ProcessExitLog.appendNew(File(dir, LOG_FILE), File(dir, SEEN_FILE), records)
        }.getOrElse { e ->
            Log.w(TAG, "Failed to persist process exit reasons: ${e.javaClass.simpleName}")
            emptyList()
        }
        added.forEach { rec ->
            Log.i(TAG, "MIKA_PROCESS_EXIT ${rec.toJsonLine()}")
        }
        return added
    }
}
