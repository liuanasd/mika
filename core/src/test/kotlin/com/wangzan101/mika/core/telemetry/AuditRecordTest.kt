package com.wangzan101.mika.core.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AuditRecordTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun jsonlStoreAppendsReadsRotatesAndClears() {
        val dir = tmp.newFolder("monitor")
        val store = AuditJsonlStore(dir, maxBytes = 256L)

        repeat(6) { i ->
            store.append(
                AuditEvent(
                    tsMs = 1_700_000_000_000L + i * 1000L,
                    kind = "op",
                    opName = "execute_tool:tap",
                    status = "ok",
                    runId = "run-1",
                    durationMs = 120L + i,
                    detail = "step=$i padding=0123456789abcdef0123456789abcdef",
                ),
            )
        }

        val recent = store.readRecent(limit = 50)
        assertTrue("Expected rotated active log to have recent entries", recent.isNotEmpty())
        assertTrue("Expected previous rotated file to exist", dir.resolve(AuditJsonlStore.PREV_FILE_NAME).isFile)
        assertEquals("execute_tool:tap", recent.last().opName)

        store.clear()
        assertTrue("Expected empty events after clear", store.readRecent().isEmpty())
    }

    @Test
    fun analyzerDetectsResourceJankLatencyAndToolFailureAlerts() {
        val events = listOf(
            AuditEvent(
                tsMs = 1000L,
                kind = "op",
                opName = "gen_ai.chat",
                status = "warn",
                runId = "r1",
                durationMs = 35_000L,
                inputTokens = 1200,
                outputTokens = 300,
                model = "qwen3-coder-30b",
            ),
            AuditEvent(
                tsMs = 2000L,
                kind = "op",
                opName = "execute_tool:shell",
                status = "error",
                runId = "r1",
                durationMs = 500L,
            ),
            AuditEvent(
                tsMs = 3000L,
                kind = "op",
                opName = "execute_tool:shell",
                status = "error",
                runId = "r1",
                durationMs = 700L,
            ),
            AuditEvent(
                tsMs = 4000L,
                kind = "op",
                opName = "task.end",
                status = "error",
                runId = "r1",
                detail = "failed: timeout",
            ),
            AuditEvent(
                tsMs = 4500L,
                kind = "op",
                opName = "desk.reply",
                status = "error",
                runId = "desk:1",
                durationMs = 10_000L,
                outputTokens = 420,
                model = "kaggle-qwen3-coder-30b",
                detail = "连接模型服务失败(读取响应超时)",
                metrics = mapOf("tps" to 42.0),
            ),
            AuditEvent(
                tsMs = 5000L,
                kind = "res",
                opName = "resource.sample",
                status = "warn",
                metrics = mapOf("pss_mb" to 720.5, "java_heap_mb" to 190.0, "display_fps" to 88.5),
            ),
        )
        val snap = ResourceSnapshot(
            sampledAtMs = 6000L,
            javaHeapUsedMb = 140.0,
            javaHeapMaxMb = 512.0,
            nativeHeapMb = 95.0,
            totalPssMb = 410.0,
            threadCount = 48,
            rxKb = 1024L,
            txKb = 256L,
            batteryPct = 82,
            charging = false,
            thermalStatus = "severe",
            screenInteractive = true,
            activeTasks = 1,
            activeVirtualDisplays = 1,
            totalFrames = 200L,
            jankFrames = 30L,
            maxFrameMs = 64.2,
            displayFps = 88.5,
        )

        val summary = AuditAnalyzer.analyze(events, snap, nowMs = 7000L)
        assertEquals(5, summary.totalOps)
        assertEquals(720.5, summary.peakPssMb, 0.01)
        assertEquals(2, summary.modelStats.size)
        val qwen = summary.modelStats.first { it.model == "qwen3-coder-30b" }
        assertEquals(8.6, qwen.avgTps, 0.1)
        assertEquals(8.6, qwen.peakTps, 0.1)
        val desk = summary.modelStats.first { it.model == "kaggle-qwen3-coder-30b" }
        assertEquals(42.0, desk.avgTps, 0.1)
        assertEquals(42.0, desk.peakTps, 0.1)
        assertEquals(1, summary.toolStats.size)
        assertEquals(2, summary.toolStats.first().failures)
        assertTrue(summary.alerts.any { it.contains("内存偏高") })
        assertTrue(summary.alerts.any { it.contains("掉帧偏高") })
        assertTrue(summary.alerts.any { it.contains("温控告警") })
        assertTrue(summary.alerts.any { it.contains("模型慢响应") })
        assertTrue(summary.alerts.any { it.contains("工具高频失败") })
        assertTrue(summary.alerts.any { it.contains("异常结束") })
        assertTrue(summary.alerts.any { it.contains("前台聊天回话失败") })

        val report = AuditAnalyzer.formatReport(summary)
        assertTrue(report.contains("Aura 运行与资源行为审计报告"))
        assertTrue(report.contains("qwen3-coder-30b"))
        assertTrue(report.contains("JankStats"))
        assertTrue(report.contains("88.5 fps"))
        assertTrue(report.contains("42.0 tok/s"))
    }
}
