package com.wangzan101.mika.cloud

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Presentation projection only. Does not assert a real task, network receipt or device action. */
class MikaCanvasProjectionTest {
    private val wish = "查一下存储"
    private val steps = (1..4).map { PlanTimelineStep(it, "核对进度", "第 $it 步") }
    private val plan = PlanStatus("a", "scope", 4, "VERIFIED_DONE", "已复核",
        goal = wish, timeline = steps, startedAt = 10_000, endedAt = 73_000)

    @Test fun revisionsSurviveEncryptedPayloadSerializationWithoutDuplicatingText() {
        val initial = "把「${DISPLAY_AMENDMENT}」当成普通文字"
        val second = initial + DISPLAY_AMENDMENT + "只看不改"
        val record = plan.copy(goalRevision = 3, goal = second + DISPLAY_AMENDMENT + "换个路径",
            turnBoundaries = listOf(PlanTurnBoundary(initial.length, 2), PlanTurnBoundary(second.length, 3)))
        val json = Json.encodeToString(record)
        assertEquals(1, Regex("换个路径").findAll(json).count())
        val restored = Json.decodeFromString<PlanStatus>(json)
        assertEquals(initial, restored.canvasTitle())
        val turns = restored.canvasTurns()
        assertEquals(listOf(initial, "只看不改", "换个路径"), turns.map { it.wish })
        assertEquals(listOf(listOf(1, 2), listOf(3), listOf(4)), turns.map { turn -> turn.steps.map { it.step } })
    }

    @Test fun legacyReplayNeverGuessesWhenUserChangedDirectionOrHowLongItTook() {
        val archived = Json.decodeFromString<PlanStatus>(
            """{"taskId":"a","scope":"scope","step":1,"state":"VERIFIED_DONE","message":"已复核","goal":"查一下；补充要求：换个路径","startedAt":1000}""")
        assertEquals(archived.goal, archived.canvasTurns().single().wish)
        assertNull(archived.elapsedLabel(100_000))
        assertEquals("1 分 3 秒", plan.elapsedLabel(100_000))
        assertNull(plan.copy(endedAt = plan.startedAt - 1).elapsedLabel(100_000))
    }

    @Test fun invalidOffsetsAndFilteredTextDoNotExposeOrCreatePhantomCorrections() {
        val broken = plan.copy(turnBoundaries = listOf(PlanTurnBoundary(Int.MAX_VALUE, 1)))
        assertEquals(wish, broken.canvasTurns().single().wish)
        assertEquals(wish, broken.canvasTitle())
        assertEquals("未保留原始愿望", broken.copy(goal = "").canvasTurns().single().wish)
        val filtered = plan.copy(goal = "general_explore" + DISPLAY_AMENDMENT + "内容",
            turnBoundaries = listOf(PlanTurnBoundary("general_explore".length, 1)))
        assertEquals("未保留原始愿望", filtered.canvasTurns().single().wish)
    }

    @Test fun onlyAnActualSameScopeLiveHoldCanResume() {
        val hold = plan.copy(state = "PAUSED_FOR_HUMAN")
        assertTrue(hold.currentCheckpoint(hold))
        assertFalse(hold.currentCheckpoint(null))
        assertFalse(hold.currentCheckpoint(plan))
        assertFalse(hold.currentCheckpoint(hold.copy(scope = "other")))
        assertFalse(hold.currentCheckpoint(hold.copy(taskId = "b")))
        assertFalse(hold.currentCheckpoint(hold.copy(unresolved = true)))
        assertFalse(hold.currentCheckpoint(hold.copy(resumeAllowed = false)))
        assertFalse(hold.currentCheckpoint(hold.copy(goal = "")))
        assertFalse(plan.currentCheckpoint(hold))
        assertFalse(hold.mayRunAgain())
        assertFalse(plan.copy(unresolved = true).mayRunAgain())
        assertTrue(plan.mayRunAgain())
    }

    @Test fun searchStatusIsNeitherASourceCountNorAClaimOfSuccess() {
        assertEquals("", steps.webCaption())
        val search = steps[0].copy(webSearchStatus = "unavailable")
        assertEquals("未取得公开资料", search.webLabel())
        assertNull(steps[0].copy(webSearchStatus = "untrusted").webLabel())
        assertEquals(" · 联网查证 2 步", listOf(search, steps[1].copy(webSearchStatus = "found")).webCaption())
    }
}
