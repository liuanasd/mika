package com.wangzan101.mika.cloud

/** A one-shot, local recovery for an acknowledged native navigation, not an action grant.
 * Neither the excluded title nor any protected content is put in a frame or receipt. */
internal class ProtectedBack {
    class Probe(val excluded: String) { var witness: Focus? = null }

    data class Focus(
        val display: Int, val task: Int, val owner: String, val window: Int,
        val generation: Long, val lastEvent: Long, val interactions: Long, val connection: Any,
    ) {
        fun sameTask(other: Focus) = display >= 0 && task > 0 && owner.isNotBlank() && window >= 0 &&
            other.window >= 0 && display == other.display && task == other.task &&
            owner == other.owner && connection === other.connection
    }

    // A new Android window id (or a planning round) does not make the same detour progress.
    private val spent = mutableSetOf<String>()

    suspend fun recover(
        origin: Focus, detour: Focus, pageKey: String, limit: Int, valid: () -> Boolean,
        focus: () -> Focus?, main: () -> Boolean, secondary: (Int, Int) -> Boolean,
        waitForChange: suspend () -> Unit,
    ): Focus? {
        if (!origin.sameTask(detour) || origin.window == detour.window ||
            origin.generation <= 0 || origin.lastEvent <= 0 ||
            detour.generation <= origin.generation || detour.lastEvent < origin.lastEvent ||
            detour.interactions != origin.interactions + (if (origin.display == 0) 1L else 0L) ||
            spent.size >= limit.coerceIn(0, 10) || pageKey.isBlank() || pageKey in spent ||
            !valid() || focus() != detour || !valid()) return null
        // Consume BEFORE dispatch. Even a rejected/uncertain key must never be replayed.
        spent.add(pageKey)
        val accepted = if (detour.display == 0) main() else secondary(detour.display, detour.window)
        if (!accepted) return null
        repeat(12) {
            waitForChange()
            if (!valid()) return null
            val after = focus() ?: return null
            if (!valid() || !origin.sameTask(after) || detour.interactions != after.interactions) return null
            when (after.window) {
                origin.window -> return after.takeIf { it.generation > detour.generation }
                detour.window -> Unit
                else -> return null
            }
        }
        return null
    }

    companion object {
        inline fun <T> onlySoft(excluded: String, title: String?, rows: List<T>, children: Int,
                                classify: (T) -> String): Boolean {
            if (title != excluded || excluded.isBlank() || rows.size !in 1..240 || children != rows.size - 1) return false
            var seen = false
            for (row in rows) when (classify(row)) {
                "OTHER" -> seen = true
                "" -> Unit
                else -> return false
            }
            return seen
        }

        // A mismatch with an inferred goal isn't proof. Only an explicit local exclusion
        // of a named destination can establish a wrong turn. Never infer it from page text.
        private val exclusion = Regex("""(?:请)?(?:不要|勿|禁止|不得|别)(?:进入|打开)([\p{L}0-9]{2,40})""")
        fun excludedPage(goal: String): String? {
            if (listOf("返回", "后退", "退回", "退出", "离开", "back").any { PlanPrivacy.prohibits(goal, it) })
                return null
            return goal.split('，', '。', '；', ',', ';', '\n')
                .mapNotNull { exclusion.matchEntire(it.trim())?.groupValues?.get(1) }.singleOrNull()
                ?.takeIf { PlanPrivacy.prohibits(goal, it) }
        }
    }
}
