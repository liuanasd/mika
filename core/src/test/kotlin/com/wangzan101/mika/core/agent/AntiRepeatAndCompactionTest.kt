package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.safety.guard.OperationGuards
import com.wangzan101.mika.core.safety.guard.Severity
import com.wangzan101.mika.core.testing.TOOLS
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AntiRepeatAndCompactionTest {
    private fun toolRoundWithImage(idx: Int): List<Message> {
        val id = "c$idx"
        return listOf(
            Message(Role.Assistant, listOf(Part.ToolCall(id, "phone_tap", """{"target":"活动$idx"}""")), Author.Mika),
            Message(
                Role.Tool,
                listOf(
                    Part.ToolResult(id, """{"ok":true,"changed":true}""", isError = false),
                    Part.Image("base64-img-$idx", "image/jpeg"),
                ),
                Author.Mika,
            ),
        )
    }

    @Test fun imageWindowTrimmingDoesNotFoldRecentStepHistory() {
        val history = listOf(Message(Role.User, listOf(Part.Text("领取王者荣耀活动奖励")), Author.User)) +
            (1..5).flatMap(::toolRoundWithImage)
        val compressor = ContextCompressor(
            tools = TOOLS,
            keepRecent = ContextCompressor.LEAN_KEEP_RECENT,
            structured = true,
            foldEvery = ContextCompressor.LEAN_FOLD_EVERY,
            slidingWindowImages = 1,
        )
        val res = compressor.compress(history, contextTokens = 128_000)
        assertEquals("Images exceeding sliding window must be trimmed without folding history", 0, res.foldedSteps)
        assertFalse(res.rewritten)
        val remainingImages = res.messages.sumOf { m -> m.parts.count { it is Part.Image } }
        assertEquals(1, remainingImages)
    }

    @Test fun stepSummaryPreservesVisitedTargetsAndFiltersGenericNavigation() {
        var summary = StepSummary(goal = "领取所有活动奖励")
        summary = summary.next("Step 1 phone_tap(累计签到送英雄) #1 → applied", emptyList(), "已领签到")
        summary = summary.next("Step 2 phone_tap(左上返回箭头) #2 → applied", emptyList(), null)
        summary = summary.next("Step 3 phone_tap(120,450) #3 → applied", emptyList(), null)
        summary = summary.next("Step 4 phone_tap(峡谷生日会) #4 → applied", emptyList(), "看完生日会")
        val rendered = summary.render(ContextCompressor.HEADER)
        val visitedSection = rendered.substringAfter("Already visited", "").substringBefore("Progress:")
        assertTrue(rendered.contains("Already visited / attempted targets"))
        assertTrue(visitedSection.contains("累计签到送英雄, 峡谷生日会"))
        assertFalse(visitedSection.contains("左上返回箭头"))
        assertFalse(visitedSection.contains("120,450"))
        assertEquals(listOf("累计签到送英雄", "峡谷生日会"), summary.visitedTargets)
    }

    @Test fun operationGuardsWarnsOnRepeatedTapTargetEvenWhenScreenChangesButAllowsScroll() {
        val g = OperationGuards()
        val tapArgs = Json.parseToJsonElement("""{"target":"立即前往","x":777,"y":854}""").jsonObject
        val backArgs = Json.parseToJsonElement("""{"target":"左上返回箭头","x":87,"y":47}""").jsonObject
        val scrollArgs = Json.parseToJsonElement("""{"direction":"down"}""").jsonObject

        // 连续对同一活动入口点击 3 次且每次屏幕指纹都变（如游戏动态背景），第 3 次应给出 repeating_action Warn
        assertTrue(g.beforeAction("phone_tap", tapArgs).isEmpty())
        g.frame("f1", 100L)
        assertTrue(g.beforeAction("phone_tap", tapArgs).isEmpty())
        g.frame("f2", 200L)
        val third = g.beforeAction("phone_tap", tapArgs)
        assertEquals(1, third.size)
        assertEquals("repeating_action", third.single().code)
        assertEquals(Severity.Warn, third.single().severity)

        // 通用返回与滚动不受重复计数限制
        repeat(6) {
            assertTrue(g.beforeAction("phone_tap", backArgs).isEmpty())
            assertTrue(g.beforeAction("phone_scroll", scrollArgs).isEmpty())
        }
    }

    @Test fun imageTrimPersistsPrefixSoSubsequentStepsStayAppendOnly() {
        val compressor = ContextCompressor(
            tools = TOOLS,
            keepRecent = ContextCompressor.LEAN_KEEP_RECENT,
            structured = true,
            foldEvery = ContextCompressor.LEAN_FOLD_EVERY,
            slidingWindowImages = 1,
        )
        val history = mutableListOf(Message(Role.User, listOf(Part.Text("持续测试前缀稳定性")), Author.User))
        for (i in 1..3) history += toolRoundWithImage(i) // 3 images > 1 + IMAGE_CACHE_SLACK(1) -> trims and persists view
        val afterTrim = compressor.compress(history, contextTokens = 128_000)
        assertEquals(1, afterTrim.messages.sumOf { m -> m.parts.count { it is Part.Image } })
        assertFalse(afterTrim.rewritten)

        // Append step 4 -> prefix up to afterTrim.messages.size must stay 100% identical (append-only KV cache safe)
        history += toolRoundWithImage(4)
        val nextStep = compressor.compress(history, contextTokens = 128_000)
        assertTrue(nextStep.messages.size > afterTrim.messages.size)
        assertEquals(afterTrim.messages, nextStep.messages.subList(0, afterTrim.messages.size))
    }
}
