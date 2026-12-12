package com.wangzan101.mika.cloud

import android.content.pm.PackageManager
import android.content.Intent
import android.provider.Settings

/** Local ranking only. A missing or weak match never forces a picker or dictates the first action. */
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

    fun shortlist(pm: PackageManager, goal: String, apps: List<Pair<String, String>>): List<Pair<String, String>> {
        val terms = fragments(PlanPrivacy.discoveryText(goal))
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
        // OS-resolved, launcher-backed capabilities keep a short list useful when no
        // app name is present. These intents are never started or accepted from the model.
        val handlers = listOf(
            Intent(Settings.ACTION_SETTINGS), Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*"),
            Intent(Intent.ACTION_VIEW).setType("vnd.android.document/directory"),
            Intent(android.provider.AlarmClock.ACTION_SET_ALARM), Intent(Intent.ACTION_VIEW).setType("image/*"),
            Intent(Intent.ACTION_WEB_SEARCH)
        ).flatMap { intent ->
            runCatching { pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                .mapNotNull { it.activityInfo?.packageName } }.getOrDefault(emptyList())
        }.distinct()
        val freq = candidates.flatMap { it.hits.keys }.groupingBy { it }.eachCount()
        val byName = candidates.sortedByDescending { c ->
            c.hits.maxOfOrNull { (word, score) -> score * 100 / (freq[word] ?: 1) } ?: 0
        }
        val suggested = byName.filter { it.hits.isNotEmpty() }.take(4)
        val system = handlers.mapNotNull { pkg -> candidates.find { it.launch.first == pkg } }
        return (suggested + system + byName).map { it.launch }.distinctBy { it.first }
    }
}
