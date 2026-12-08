package com.wangzan101.mika.core.learn.memory

/** 跨会话任务摘要的检索:按关键词、App 包名、时间范围筛,给回最相关的几条(最新的在前)。 */
class TaskMemoryIndex(private val items: List<TaskMemory>) {

    /** 一层索引里的一条:标题、时间、用到的 App/网站、一句话结论和步数,不给步骤原文。 */
    data class Hit(
        val id: String,
        val goal: String,
        val conclusion: String,
        val apps: List<String>,
        val sites: List<String>,
        val createdAt: Long,
        val steps: Int,
    )

    /** [query] 在目标、结论、应用域名与步骤标签里检索（支持分词匹配与加权打分，同分按最新优先）。 */
    fun search(query: String, app: String?, since: Long?, limit: Int): List<TaskMemory> {
        val q = query.trim()
        val appKey = app?.trim()?.takeIf { it.isNotEmpty() }
        val filtered = items.asSequence()
            .filter { since == null || it.createdAt >= since }
            .filter { appKey == null || it.apps.contains(appKey) }
        if (q.isEmpty()) {
            return filtered
                .sortedByDescending { it.createdAt }
                .take(limit)
                .toList()
        }
        val qLower = q.lowercase()
        val qTerms = Tokenize.terms(qLower, withUnigrams = true).distinct()
        return filtered.mapNotNull { item ->
            val score = scoreItem(item, q, qLower, qTerms)
            if (score <= 0.0) null else item to score
        }
            .sortedWith(compareByDescending<Pair<TaskMemory, Double>> { it.second }.thenByDescending { it.first.createdAt })
            .take(limit)
            .map { it.first }
            .toList()
    }

    private fun scoreItem(
        item: TaskMemory,
        q: String,
        qLower: String,
        qTerms: List<String>,
    ): Double {
        var score = 0.0
        if (item.goal.contains(q, ignoreCase = true)) score += 4.0
        if (item.conclusion.contains(q, ignoreCase = true)) score += 3.0
        if (item.apps.any { it.contains(qLower, ignoreCase = true) } ||
            item.sites.any { it.contains(qLower, ignoreCase = true) }
        ) {
            score += 3.0
        }
        if (item.steps.any { it.label.contains(q, ignoreCase = true) }) score += 2.0

        if (qTerms.isNotEmpty()) {
            val hasMultiChar = qTerms.any { !com.wangzan101.mika.core.learn.memory.Tokenize.isUnigram(it) }
            val activeTerms = if (hasMultiChar) qTerms.filterNot(com.wangzan101.mika.core.learn.memory.Tokenize::isUnigram) else qTerms
            val goalTerms = Tokenize.terms(item.goal.lowercase(), withUnigrams = !hasMultiChar).toSet()
            val concTerms = Tokenize.terms(item.conclusion.lowercase(), withUnigrams = !hasMultiChar).toSet()
            val appTerms = (item.apps + item.sites).flatMap { Tokenize.terms(it.lowercase(), withUnigrams = !hasMultiChar) }.toSet()
            val stepTerms = item.steps.flatMap { Tokenize.terms(it.label.lowercase(), withUnigrams = !hasMultiChar) }.toSet()
            for (t in activeTerms) {
                val w = if (Tokenize.isUnigram(t)) 0.35 else 1.0
                if (t in goalTerms) score += 2.0 * w
                if (t in concTerms) score += 1.5 * w
                if (t in appTerms) score += 1.5 * w
                if (t in stepTerms) score += 1.0 * w
            }
        }
        return score
    }

    companion object {
        fun hit(m: TaskMemory): Hit =
            Hit(m.id, m.goal, m.conclusion, m.apps, m.sites, m.createdAt, m.steps.size)
    }
}
