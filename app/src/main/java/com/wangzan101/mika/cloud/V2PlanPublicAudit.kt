package com.wangzan101.mika.cloud

import android.util.Log
import com.wangzan101.mika.core.cloud.PlanProgress

/**
 * Dev-only receipt of the Relay's public SSE projection. Unknown progress
 * templates still render but never enter logcat. No free-form provider fields,
 * nested results, goals, control labels, URLs or request headers are recorded.
 */
internal object V2PlanPublicAudit {
    private val announcements = setOf(
        "目标已更新" to "已更新目标，保留之前的发现和当前页面。",
        "检查重复路径" to "最近几个页面反复出现，正在核对是否有新发现。",
        "理解目标" to "正在理解你的目标，结合当前画面寻找入口。",
        "尝试其他路径" to "页面没有明显变化，正在寻找其他办法。",
        "核对页面" to "正在查看打开的页面，寻找目标入口。",
        "核对页面" to "点击后页面有变化，正在核对是否达到目标。",
        "核对页面" to "正在查看滚动后出现的内容。",
        "核对页面" to "正在核对输入后的页面状态。",
        "核对页面" to "正在从返回后的页面重新寻找入口。",
        "核对页面" to "正在对照当前页面和你的目标，判断下一步。",
        "重新规划" to "正在重新思考，仍在处理这一步。",
    )
    private val results = setOf("打开应用", "点击控件", "滚动页面", "输入内容", "返回上页", "等待页面",
        "查看页面", "确认结果", "未能完成", "任务完成", "等待接管", "任务停止")

    fun record(task: String, event: PlanProgress, diagnostic: V33DevPerception?) {
        val prefix = "task_id=$task step_index=${event.step} stage_label=${event.stageLabel}"
        if (event.goalStatus.isEmpty()) {
            if (event.stageLabel == "深度探索" && !event.modelSummary) {
                // PlanStream admits only three exact Relay-owned envelopes here.
                val phase = when (event.webSearchStatus) {
                    "searching" -> V33DevPerception.ResearchPhase.PLAN
                    "fetching" -> V33DevPerception.ResearchPhase.CHECK
                    "" -> V33DevPerception.ResearchPhase.SUMMARIZE
                    else -> return
                }
                // Same bounded Dev ring as perception, including on ROMs that drop logcat.
                diagnostic?.research(phase)
                Log.i("MikaPlanStream", "step_index=${event.step} event=progress research_phase=${phase.number}")
            } else if (event.webSearchStatus.isNotEmpty() || event.modelSummary) {
                Log.i("MikaPlanStream", "task_id=" + task + " step_index=" + event.step +
                    " event=progress web_search_status=" + event.webSearchStatus.ifBlank { "none" } +
                    " summary_source=" + if (event.modelSummary) "model" else "relay")
            } else if (event.stageLabel to event.thoughtSummary in announcements)
                Log.i("MikaPlanStream", "$prefix event=progress thought_summary=${event.thoughtSummary}")
        } else if (event.stageLabel in results) {
            // Both status and verb are decoded from closed enums by PlanStream.
            Log.i("MikaPlanStream", "$prefix event=result goal_status=${event.goalStatus} action=${event.actionType}")
        }
    }
}
