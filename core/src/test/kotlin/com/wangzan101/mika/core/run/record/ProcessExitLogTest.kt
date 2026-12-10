package com.wangzan101.mika.core.run.record

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class ProcessExitLogTest {
    @Test
    fun mapsCommonAndroidExitReasonsToReadableNames() {
        assertEquals("LOW_MEMORY", ProcessExitLog.reasonName(3))
        assertEquals("CRASH", ProcessExitLog.reasonName(4))
        assertEquals("ANR", ProcessExitLog.reasonName(6))
        assertEquals("EXCESSIVE_RESOURCE_USAGE", ProcessExitLog.reasonName(9))
        assertEquals("USER_STOPPED", ProcessExitLog.reasonName(11))
        assertEquals("FREEZER", ProcessExitLog.reasonName(14))
        assertEquals("CODE_99", ProcessExitLog.reasonName(99))
    }

    @Test
    fun appendsNewRecordsChronologicallyAndDeduplicatesAcrossRestarts() {
        val dir = Files.createTempDirectory("exit-log-test").toFile()
        try {
            val logFile = dir.resolve("process_exit_reasons.jsonl")
            val seenFile = dir.resolve("process_exit_seen.txt")
            val r2 = ProcessExitRecord(
                pid = 2002,
                processName = "com.wangzan101.mika",
                reasonCode = 3,
                reasonName = "LOW_MEMORY",
                status = 9,
                importance = 400,
                pssKb = 98_000,
                rssKb = 150_000,
                timestampMs = 2_000L,
                description = "lmk kill \"bg\"\nline2",
            )
            val r1 = ProcessExitRecord(
                pid = 1001,
                processName = "com.wangzan101.mika",
                reasonCode = 14,
                reasonName = "FREEZER",
                status = 0,
                importance = 300,
                pssKb = 60_000,
                rssKb = 100_000,
                timestampMs = 1_000L,
                description = "frozen by OriginOS",
            )

            val firstAdded = ProcessExitLog.appendNew(logFile, seenFile, listOf(r2, r1))
            assertEquals(listOf(1001, 2002), firstAdded.map { it.pid })
            val lines = logFile.readLines()
            assertEquals(2, lines.size)
            assertTrue(lines[0].contains("\"reason\":\"FREEZER\""))
            assertTrue(lines[1].contains("\"reason\":\"LOW_MEMORY\""))
            assertTrue(lines[1].contains("\\\"bg\\\"\\nline2"))

            // Second call with overlapping records must deduplicate and only append r3
            val r3 = r2.copy(pid = 3003, timestampMs = 3_000L, reasonCode = 4, reasonName = "CRASH")
            val secondAdded = ProcessExitLog.appendNew(logFile, seenFile, listOf(r1, r2, r3))
            assertEquals(listOf(3003), secondAdded.map { it.pid })
            assertEquals(3, logFile.readLines().size)
        } finally {
            dir.deleteRecursively()
        }
    }
}
