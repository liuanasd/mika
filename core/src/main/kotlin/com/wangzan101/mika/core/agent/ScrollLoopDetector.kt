package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** Advises once per streak. Reads between scrolls are not a change in strategy. */
internal class ScrollLoopDetector {
    private var count = 0
    private var advised = false

    fun feed(verb: Verb?, result: ToolExecution): Boolean {
        val ok = result.content["ok"] == JsonPrimitive(true)
        if (verb in NAVIGATION && ok && (result.changed == true || result.content["changed"] == JsonPrimitive(true))) {
            count = 0
            advised = false
            return false
        }
        val scrolls = when (verb) {
            Verb.Scroll, Verb.Swipe -> 1
            Verb.Collect, Verb.PhoneFind -> (result.content["scrolls"] as? JsonPrimitive)?.intOrNull?.coerceIn(0, LIMIT) ?: 0
            else -> 0
        }
        count = (count + scrolls).coerceAtMost(LIMIT)
        if (advised || count < LIMIT) return false
        advised = true
        return true
    }

    companion object {
        const val LIMIT = 3
        const val SOURCE = "scroll_without_navigation"
        private val NAVIGATION = setOf(Verb.Tap, Verb.Back, Verb.PressKey, Verb.TypeText, Verb.ClearText, Verb.LaunchApp)
    }
}
