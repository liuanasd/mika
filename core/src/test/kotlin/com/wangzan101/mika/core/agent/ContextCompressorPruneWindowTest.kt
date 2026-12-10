package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.testing.TOOLS
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextCompressorPruneWindowTest {
    private fun heavyObserveJson(step: Int): String {
        val elems = (1..25).joinToString(",") { i ->
            """{"ref":"@e$i","role":"button","name":"Step $step Item $i with descriptive UI text","clickable":true,"bounds":[10,${i * 40},900,${i * 40 + 35}]}"""
        }
        return """{"ok":true,"snapshotId":"snap-$step","packageName":"com.android.settings","elements":[$elems]}"""
    }

    @Test
    fun prunesHeavyHistoricalScreenTreesBeyondRecentWindowWithoutWaitingFor20kTokens() {
        val compressor = ContextCompressor(
            tools = TOOLS,
            keepRecent = ContextCompressor.LEAN_KEEP_RECENT,
            structured = true,
            triggerOverride = ContextCompressor.LEAN_TRIGGER_TOKENS,
            foldEvery = ContextCompressor.LEAN_FOLD_EVERY,
            slidingWindowImages = ContextCompressor.DEFAULT_SLIDING_WINDOW_IMAGES,
            screenPruneWindow = ContextCompressor.LEAN_SCREEN_PRUNE_WINDOW,
        )
        val history = mutableListOf(Message(Role.User, listOf(Part.Text("读取设置页面信息")), Author.User))
        var latestOut: Compressed? = null
        for (step in 1..5) {
            val cid = "obs-$step"
            history += Message(Role.Assistant, listOf(Part.ToolCall(cid, "phone_observe", "{}")), Author.Mika)
            history += Message(Role.Tool, listOf(Part.ToolResult(cid, heavyObserveJson(step), isError = false)), Author.Mika)
            latestOut = compressor.compress(history, contextTokens = 128_000)
        }
        val out = requireNotNull(latestOut)
        val toolContents = out.messages.flatMap { it.parts }.filterIsInstance<Part.ToolResult>().map { it.content }
        val fullHeavyCount = toolContents.count { it.length >= ContextCompressor.SCREEN_PRUNE_MIN_CHARS }
        val omittedCount = toolContents.count { HistoryPruner.OMITTED in it }
        assertTrue("Expected older heavy UI trees to be pruned, got fullHeavyCount=$fullHeavyCount", fullHeavyCount <= 3)
        assertTrue("Expected pruned placeholder in older screen steps, got omittedCount=$omittedCount", omittedCount >= 1)
        assertTrue("Latest step full UI tree must remain intact", toolContents.last().contains("Step 5 Item 1"))
    }
}
