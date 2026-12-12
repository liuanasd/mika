package com.wangzan101.mika.cloud

import android.content.pm.PackageManager

/**
 * Resolve an omitted app using only this device's current public entry metadata. This is
 * discovery, not a task router: no fixed app, intent URI, vendor-specific path, remote
 * permission or history. Only the winning launcher's public identity leaves this process;
 * descriptions, activity labels, query terms and the remaining installed list do not.
 */
internal object V2EntryDiscovery {
    private val words = Regex("""[一-鿿㐀-䶿]{2,}|[a-z][a-z0-9]{2,}""")

    private fun fragments(text: String): Set<String> = buildSet {
        for (match in words.findAll(text)) {
            val word = match.value
            if (word.first() in 'a'..'z') {
                add(word)
            } else {
                for (size in 2..minOf(8, word.length)) addAll(word.windowed(size))
            }
        }
    }

    private class Candidate(val launch: Pair<String, String>) {
        val hits = mutableMapOf<String, Int>()

        fun consider(metadata: CharSequence?, terms: Set<String>, strength: Int) {
            val name = metadata?.take(96)?.toString()?.let(PlanApplications::folded) ?: return
            if (name.length < 2) return
            for (term in terms) {
                if (!name.contains(term)) continue
                // A short title must supply a meaningful part, not just an arbitrary interior
                // syllable. A description alone can corroborate a target, never nominate one.
                val exact = name == term
                val boundary = name.startsWith(term) || name.endsWith(term)
                if (!boundary && term.length < 3 && strength > 0) continue
                val score = strength + term.length.coerceAtMost(8) +
                    (if (exact) 5 else if (boundary) 2 else 0)
                hits[term] = maxOf(hits[term] ?: 0, score)
            }
        }
    }

    /**
     * Ignore generic, non-distinguishing terms shared by launchers. No term can be selected
     * by a model. A tied name/signature remains a local ambiguity, not a grant to both apps.
     */
    fun find(pm: PackageManager, goal: String, apps: List<Pair<String, String>>): Pair<String, String>? {
        val terms = fragments(PlanPrivacy.discoveryText(goal))
        if (terms.isEmpty()) return null
        val candidates = apps.filterNot { PlanPrivacy.prohibits(goal, it.second) }.map(::Candidate)
        for (candidate in candidates) {
            val (pkg, label) = candidate.launch
            candidate.consider(label, terms, 8)
            // Inspect static labels only. Resolving an activity does not launch it; final
            // execution always starts the normal re-validated package launcher.
            runCatching {
                val info = pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES)
                info.applicationInfo?.let {
                    candidate.consider(it.loadLabel(pm), terms, 8)
                    if (it.descriptionRes != 0) candidate.consider(it.loadDescription(pm), terms, -8)
                }
                val seen = hashSetOf<Int>()
                for (activity in info.activities.orEmpty()) {
                    if (!activity.enabled || !activity.exported || activity.packageName != pkg ||
                        activity.permission != null || activity.labelRes == 0 && activity.nonLocalizedLabel == null ||
                        activity.labelRes != 0 && !seen.add(activity.labelRes)) continue
                    candidate.consider(activity.loadLabel(pm), terms, 5)
                }
            }
        }
        val frequency = candidates.flatMap { it.hits.keys }.groupingBy { it }.eachCount()
        val ranked = candidates.mapNotNull { candidate ->
            val evidence = candidate.hits.filterKeys { frequency[it] == 1 }
            val best = evidence.maxByOrNull { it.value } ?: return@mapNotNull null
            // Two unrelated signals are stronger than overlapping n-grams from one phrase.
            val other = evidence.any { (name, _) -> !name.contains(best.key) && !best.key.contains(name) }
            val score = best.value + if (other) 2 else 0
            if (score >= 12) candidate.launch to score else null
        }.sortedByDescending { it.second }
        val winner = ranked.firstOrNull() ?: return null
        if (ranked.size > 1 && ranked[1].second + 2 >= winner.second) return null
        if (apps.count { PlanApplications.folded(it.second) == PlanApplications.folded(winner.first.second) } != 1)
            return null
        return winner.first
    }
}
