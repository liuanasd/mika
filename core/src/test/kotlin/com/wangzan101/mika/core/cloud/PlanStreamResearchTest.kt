package com.wangzan101.mika.core.cloud

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlanStreamResearchTest {
    private val signals = listOf(
        "云端深度探索中（1/3），正在拆分查证目标。" to "searching",
        "云端深度探索中（2/3），正在交叉查证公开资料。" to "fetching",
        "云端深度探索中（3/3），正在汇总可用线索。" to null,
    )

    private fun event(summary: String, web: String?, stage: String = "深度探索", source: String? = null): JsonObject =
        buildJsonObject {
            put("stage_label", stage)
            put("thought_summary", summary)
            if (web != null) put("web_search_status", web)
            if (source != null) put("summary_source", source)
        }

    @Test fun acceptsExactlyTheThreeRelayEnvelopesAsProgressNotActions() {
        for ((text, web) in signals) {
            assertEquals(PlanProgress(7, "深度探索", text, webSearchStatus = web.orEmpty()),
                event(text, web).planProgress(7))
        }
    }

    @Test fun rejectsMisattributionWrongStageOrMismatchedWebState() {
        for ((text, web) in signals) {
            for (source in listOf("model", "relay", "")) assertNull(event(text, web, source = source).planProgress(1))
            for (wrong in listOf("searching", "fetching", "found", "unavailable", "", null)) {
                if (wrong != web) assertNull(event(text, wrong).planProgress(1))
            }
        }
    }

    @Test fun rejectsAlteredDeepResearchAndAcceptsFullChineseCoT() {
        for ((text, web) in signals) {
            assertNull(event(text + "附加", web).planProgress(2))
            assertNull(event(text.replace("/3", "/9"), web).planProgress(2))
        }
        assertNull(event("正在查证。", "searching").planProgress(2))
        val fullCot = "因为当前页面显示 15 条 C++ 实习岗位，所以我先点击第一条查看 JD 详情；若未响应再偏移点击。"
        assertEquals(PlanProgress(2, "核对页面", fullCot, modelSummary = true),
            event(fullCot, null, "核对页面", "model").planProgress(2))
        assertEquals(PlanProgress(2, "核对页面", "查看页面。", modelSummary = true),
            event("查看页面。", null, "核对页面", "model").planProgress(2))
    }
}
