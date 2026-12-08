package com.wangzan101.mika.core.learn.memory

/**
 * 实时异步用户肖像触发策略（显式指令即时触发 + 3~5 轮阈值 / 20 秒空闲防抖 + 摘要去重）：
 * 保持热路径零阻塞，所有状态变更均为纯内存原子化计算，方便单测直接验证边界条件。
 */
enum class PortraitTriggerKind {
    None,
    ExplicitImmediate,
    TurnCadence,
    IdleTimeout,
}

data class PortraitTriggerPlan(
    val kind: PortraitTriggerKind,
    val debounceMs: Long,
    val utterances: List<String>,
    val summary: String,
    val fingerprint: String,
)

object PortraitTriggerPolicy {
    const val DEFAULT_TURN_CADENCE = 3
    const val EXPLICIT_DEBOUNCE_MS = 150L
    const val TURN_CADENCE_DEBOUNCE_MS = 400L
    const val IDLE_DEBOUNCE_MS = 2_500L

    internal val EXPLICIT_USER_RE = Regex(
        "记住|请记住|帮我记|以后都|以后每次|以后一律|以后不要|以后别|以后尽量|以后请|以后回答|以后回复|不要再|别再|别用|切勿|千万别|永久|永远别|务必每次|习惯用|偏好用|改为|换成|改成|其实我|我一般|我平时|我更喜欢|不用那么|不用只|不要只|取消之前|remember\\s+that|from\\s+now\\s+on|always\\s+|never\\s+",
        RegexOption.IGNORE_CASE,
    )

    fun containsExplicitCommand(text: String): Boolean =
        text.isNotBlank() && EXPLICIT_USER_RE.containsMatchIn(text)

    fun buildFingerprint(utterances: List<String>, summary: String): String {
        val u = utterances.joinToString("\u0001") { it.trim() }
        val s = summary.trim().take(240)
        return "${u.hashCode()}:${u.length}:${s.hashCode()}:${s.length}"
    }
}

class PortraitSessionTriggerTracker(
    private val turnCadence: Int = PortraitTriggerPolicy.DEFAULT_TURN_CADENCE,
    private val explicitDebounceMs: Long = PortraitTriggerPolicy.EXPLICIT_DEBOUNCE_MS,
    private val turnCadenceDebounceMs: Long = PortraitTriggerPolicy.TURN_CADENCE_DEBOUNCE_MS,
    private val idleDebounceMs: Long = PortraitTriggerPolicy.IDLE_DEBOUNCE_MS,
) {
    private data class ConvState(
        val bufferedUtterances: MutableList<String> = mutableListOf(),
        var lastSummary: String = "",
        var turnsSinceDistill: Int = 0,
        var lastDistilledFingerprint: String? = null,
    )

    private val lock = Any()
    private val sessions = HashMap<String, ConvState>()

    fun recordTurn(
        conversationId: String,
        newUtterances: List<String>,
        summary: String,
        immediate: Boolean = false,
    ): PortraitTriggerPlan {
        val key = conversationId.ifBlank { "default" }
        val cleanNew = newUtterances.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleanNew.isEmpty()) {
            return PortraitTriggerPlan(PortraitTriggerKind.None, 0L, emptyList(), "", "")
        }
        val cleanSummary = summary.trim().take(400)
        synchronized(lock) {
            val st = sessions.getOrPut(key) { ConvState() }
            for (u in cleanNew) {
                if (st.bufferedUtterances.lastOrNull() != u) {
                    st.bufferedUtterances += u
                    if (st.bufferedUtterances.size > MAX_BUFFERED) {
                        st.bufferedUtterances.removeAt(0)
                    }
                }
            }
            if (cleanSummary.isNotBlank()) st.lastSummary = cleanSummary
            val snapshotUtterances = st.bufferedUtterances.toList()
            val fp = PortraitTriggerPolicy.buildFingerprint(snapshotUtterances, st.lastSummary)
            if (fp == st.lastDistilledFingerprint) {
                return PortraitTriggerPlan(PortraitTriggerKind.None, 0L, emptyList(), "", fp)
            }
            st.turnsSinceDistill++
            val explicit = cleanNew.any(PortraitTriggerPolicy::containsExplicitCommand) ||
                snapshotUtterances.any(PortraitTriggerPolicy::containsExplicitCommand)
            val (kind, delayMs) = when {
                explicit -> PortraitTriggerKind.ExplicitImmediate to explicitDebounceMs
                immediate -> PortraitTriggerKind.ExplicitImmediate to explicitDebounceMs
                st.turnsSinceDistill >= turnCadence -> PortraitTriggerKind.TurnCadence to turnCadenceDebounceMs
                else -> PortraitTriggerKind.IdleTimeout to idleDebounceMs
            }
            return PortraitTriggerPlan(
                kind = kind,
                debounceMs = delayMs,
                utterances = snapshotUtterances,
                summary = st.lastSummary,
                fingerprint = fp,
            )
        }
    }

    fun markDistilled(conversationId: String, fingerprint: String) {
        val key = conversationId.ifBlank { "default" }
        synchronized(lock) {
            val st = sessions.getOrPut(key) { ConvState() }
            st.lastDistilledFingerprint = fingerprint
            st.turnsSinceDistill = 0
            st.bufferedUtterances.clear()
            st.lastSummary = ""
        }
    }

    fun clearAll() {
        synchronized(lock) { sessions.clear() }
    }

    private companion object {
        const val MAX_BUFFERED = 12
    }
}
