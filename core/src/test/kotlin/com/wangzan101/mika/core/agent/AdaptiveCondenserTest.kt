package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.TokenEstimate
import com.wangzan101.mika.core.testing.TOOLS
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveCondenserTest {
    private val tools = TOOLS

    private fun bigScreenJson(): String {
        val treeNodes = (1..80).joinToString(",") { i ->
            """{"role":"TextView","ref":"@e$i","clickable":true,"children":[{"role":"View","ref":"@c$i"}]}"""
        }
        return """{"ok":true,"screen":{"snapshotId":"p1","full":true,"elements":[{"ref":"@e3183","role":"Button","name":"立即沟通","center":{"x":500,"y":953}}],"tree":[$treeNodes]}}"""
    }

    @Test
    fun slimScreenTreesStripsDuplicateTreeWhileKeepingClickableElements() {
        val raw = bigScreenJson()
        val msgs = listOf(
            Message(Role.User, listOf(Part.Text("继续投递C++实习")), Author.User),
            Message(Role.Tool, listOf(Part.ToolResult("c1", raw, isError = false)), Author.Mika),
        )
        val slimmed = HistoryPruner.slimScreenTrees(msgs)
        val content = (slimmed[1].parts.single() as Part.ToolResult).content
        assertFalse("Duplicate tree array should be stripped", "\"tree\":[" in content)
        assertTrue("Clickable button ref must be preserved", "@e3183" in content && "立即沟通" in content)
        assertTrue("Token count should drop significantly", TokenEstimate.of(slimmed) < TokenEstimate.of(msgs) * 0.4)
    }

    @Test
    fun overflowLearnsRealServerCapAndShrinksOversizedLatestScreenEvenWhenConfiguredWindowIs64K() {
        val compressor = ContextCompressor(tools, keepRecent = 6, structured = true, diffScreens = true, adaptiveOverflow = true)
        val history = listOf(
            Message(Role.User, listOf(Part.Text("打开BOSS直聘投递C++实习")), Author.User),
            Message(Role.Assistant, listOf(Part.ToolCall("c1", "phone_list_apps", "{}")), Author.Mika),
            Message(Role.Tool, listOf(Part.ToolResult("c1", """{"ok":true,"apps":[{"package":"com.hpbr.bosszhipin","label":"BOSS直聘"}]}""", false)), Author.Mika),
            Message(Role.Assistant, listOf(Part.ToolCall("c2", "phone_launch_app", """{"package":"com.hpbr.bosszhipin"}""")), Author.Mika),
            Message(Role.Tool, listOf(Part.ToolResult("c2", bigScreenJson(), false)), Author.Mika),
        )
        val beforeEst = TokenEstimate.of(compressor.current(history, contextTokens = 64_000))
        val shrunk = compressor.overflow(
            history = history,
            contextTokens = 64_000,
            fixedOverhead = 14_000,
            lastSentTotalTokens = 24_000,
        )
        assertTrue("Overflow must shrink even when configured contextTokens=64000", shrunk)
        val after = compressor.current(history, contextTokens = 64_000)
        assertTrue("After overflow message estimate must be strictly smaller", TokenEstimate.of(after) < beforeEst)
        val joined = after.flatMap { it.parts }.filterIsInstance<Part.ToolResult>().joinToString("\n") { it.content }
        assertTrue("Latest clickable button must still remain after stage-1 slimming", "立即沟通" in joined)
    }

    @Test
    fun progressiveCompactionPolicyAllowsTwoStagesAndPreservesLegacyOverload() {
        val initial = CompactionState()
        val (s1, retry1) = CompactionPolicy.overflow(initial, retriesUsed = 0) { true }
        assertTrue(s1.aggressive)
        assertTrue(retry1)
        val (s2, retry2) = CompactionPolicy.overflow(s1, retriesUsed = 1) { true }
        assertTrue(retry2)
        val (_, retry3) = CompactionPolicy.overflow(s2, retriesUsed = 2) { true }
        assertFalse(retry3)

        val (_, legacyFirst) = CompactionPolicy.overflow(initial, retried = false) { true }
        val (_, legacySecond) = CompactionPolicy.overflow(initial, retried = true) { true }
        assertTrue(legacyFirst)
        assertFalse(legacySecond)
    }
}
