package com.wangzan101.mika.core.frontdesk

/**
 * 判断运行中对话里用户新发的一句是否应当不经前台 LLM，直接高优先级快转进当前唯一运行中的后台任务。
 *
 * 纯停止/取消、纯查进度、纯客套确认仍交由前台 LLM 处理（触发 cancel_task 或口头回复），
 * 其余任何补充要求、纠偏或转向指令立即直投运行中的任务收件箱。
 */
object DeskSteerPolicy {
    private val STRIP_PUNCTUATION = Regex("""[\s\p{P}\p{S}]+""")

    private val PURE_CANCEL = setOf(
        "停", "停下", "停一下", "停止", "别做了", "别弄了", "别搞了", "别查了", "别点了",
        "别发了", "别买了", "别订了", "不用了", "算了", "取消", "中止", "终止", "放弃",
        "stop", "cancel", "abort", "quit", "nevermind", "never mind",
    )

    private val PURE_STATUS = setOf(
        "进度", "进度怎么样", "现在怎么样", "怎么样了", "到哪了", "到哪一步了",
        "好了吗", "做好了吗", "做完了吗", "完成了吗", "在干嘛", "在做什么", "搞定了吗",
        "status", "progress", "how is it going", "are you done",
    )

    private val PURE_ACK = setOf(
        "好", "好的", "嗯", "嗯嗯", "行", "可以", "收到", "谢谢", "多谢", "明白", "了解",
        "ok", "okay", "yes", "yeah", "thanks", "thank you", "got it",
    )

    fun shouldFastSteer(text: String): Boolean {
        val raw = text.trim()
        if (raw.isEmpty()) return false
        val normalized = STRIP_PUNCTUATION.replace(raw.lowercase(), "")
        if (normalized.isEmpty()) return false
        if (normalized in PURE_CANCEL || normalized in PURE_STATUS || normalized in PURE_ACK) return false
        return true
    }
}
