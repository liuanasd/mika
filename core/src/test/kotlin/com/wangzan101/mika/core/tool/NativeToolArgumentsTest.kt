package com.wangzan101.mika.core.tool

import org.junit.Test

class NativeToolArgumentsTest {
    @Test fun closedGrammar() { check(runCases() == 66) }

    companion object {
        fun runCases(): Int {
            var count = 0
            fun cases(kind: NativeToolArguments.Kind, expected: Boolean, vararg raw: String) {
                raw.forEachIndexed { index, value ->
                    check(NativeToolArguments.valid(kind, value) == expected) { "${kind.name}/$expected/$index" }
                    count++
                }
            }
            val observe = NativeToolArguments.Kind.OBSERVE
            val list = NativeToolArguments.Kind.LIST_ELEMENTS
            val back = NativeToolArguments.Kind.BACK
            val launch = NativeToolArguments.Kind.LAUNCH_APP
            val tap = NativeToolArguments.Kind.TAP
            val scroll = NativeToolArguments.Kind.SCROLL
            for (kind in listOf(observe, list, back)) {
                cases(kind, true, "{}", " \t{\r\n } ")
                cases(kind, false, "", "null", "[]", "{", "{\"reason\":\"ok\"}", "{}{}", "{\u00a0}", " ".repeat(511) + "{}")
            }
            cases(launch, true, """{"package":"com.android.settings"}""")
            cases(launch, false, "{}", """{"package":"other.app"}""", """{"package":"com.android.settings","cold":false}""",
                """{"package":"other.app","package":"com.android.settings"}""", """{"package":"com.android.settings","user":3}""",
                """{"package":"com.android.settings","wait":3}""", """{"package":"com.android.setting\u0073"}""")
            cases(tap, true, """{"ref":"@e1","snapshotId":"p1"}""", """{ "snapshotId":"p9999999", "ref":"@e9999" }""")
            cases(tap, false, "{}", """{"ref":"@e1"}""", """{"ref":"@v1","snapshotId":"p1"}""", """{"ref":"@e01","snapshotId":"p1"}""",
                """{"ref":"@e10000","snapshotId":"p1"}""", """{"ref":"@e1","snapshotId":"p10000000"}""",
                """{"ref":"@e1","snapshotId":"p1","x":3}""", """{"ref":"@e1","snapshotId":"p1","ref":"@e2"}""",
                """{"ref":"@e1","snapshotId":"p1",}""", """{"ref":"@e1","snapshotId":"p0"}""")
            cases(scroll, true, """{"direction":"up"}""", """{"direction":"down","amount":3}""", """{"amount":3,"direction":"up"}""")
            cases(scroll, false, "{}", """{"direction":"left"}""", """{"direction":"up","amount":"3"}""",
                """{"direction":"up","amount":3.0}""", """{"direction":"up","amount":null}""", """{"direction":"up","amount":4}""",
                """{"direction":"up","x":3}""", """{"direction":"up","direction":"down"}""")
            val canonical = String(charArrayOf('x'))
            val counterfeit = String(charArrayOf('x'))
            check(canonical == counterfeit && canonical !== counterfeit)
            check(NativeToolArguments.bound(observe, canonical, canonical, "{}")); count++
            check(!NativeToolArguments.bound(observe, canonical, counterfeit, "{}")); count++
            check(!NativeToolArguments.bound(observe, null, null, "{}")); count++
            check(!NativeToolArguments.bound(observe, canonical, null, "{}")); count++
            check(!NativeToolArguments.bound(observe, canonical, canonical, "null")); count++
            return count
        }
    }
}
