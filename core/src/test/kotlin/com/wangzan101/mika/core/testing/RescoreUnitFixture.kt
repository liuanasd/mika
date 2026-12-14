package com.wangzan101.mika.core.testing

import com.wangzan101.mika.core.run.record.RunEvent
import java.io.File

/** 单测专用的合成记录，仅写入临时目录，不是设备实测或历史评测。 */
internal object RescoreUnitFixture {
    const val GOAL = "屏幕上显示的公园叫什么？"

    fun writeEvents(dir: File, corrected: Boolean) {
        val wrong = "「春山公园」"
        val right = "「星湖公园」"
        val events = buildList<RunEvent> {
            add(RunEvent.TaskStarted(1L, GOAL, "unit-fixture"))
            add(RunEvent.Observed(2L, 1, "名称：星湖公园"))
            add(RunEvent.ModelReply(3L, 2, wrong, null, null, null, null, null))
            add(RunEvent.Verifier(4L, "pass", """{"reason":"first"}""", step = 2))
            if (corrected) {
                // 第二次核查先于回复落盘；按步骤配对而不是按日志先后猜测。
                add(RunEvent.Verifier(5L, "pass", """{"reason":"retry"}""", step = 3))
                add(RunEvent.ModelReply(6L, 3, right, null, null, null, null, null))
            } else {
                // 事后才出现的同名地点不能反过来给早先的回答背书。
                add(RunEvent.Observed(5L, 3, "名称：春山公园"))
            }
            add(RunEvent.TaskEnded(7L, "succeeded", if (corrected) right else wrong))
        }
        check(dir.mkdirs())
        File(dir, "events.jsonl").writeText(events.joinToString("\n", postfix = "\n") { RunEvent.encode(it) })
    }
}
