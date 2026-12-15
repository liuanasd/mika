package com.wangzan101.mika.cloud

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayBackAndSlotTest {
    private val connection = Any()
    private val origin = ProtectedBack.Focus(2, 39, "owned.app", 103, 14, 120, 7, connection)
    private val detour = origin.copy(window = 501, generation = 16, lastEvent = 150)
    private val returned = origin.copy(generation = 17, lastEvent = 180)
    private var mainCalls = 0
    private val sideCalls = mutableListOf<Pair<Int, Int>>()

    private suspend fun exercise(
        guard: ProtectedBack = ProtectedBack(), source: ProtectedBack.Focus = origin,
        page: ProtectedBack.Focus = detour, live: ProtectedBack.Focus? = page,
        after: ProtectedBack.Focus? = returned, accepted: Boolean = true, limit: Int = 3,
        key: String = "hash", valid: () -> Boolean = { true },
    ): ProtectedBack.Focus? {
        var first = true
        return guard.recover(source, page, key, limit, valid,
            focus = { if (first) { first = false; live } else after },
            main = { mainCalls++; accepted },
            secondary = { display, window -> sideCalls += display to window; accepted },
            waitForChange = {})
    }

    @Test fun secondaryDisplayNeverCallsMainGlobalBack() = runBlocking {
        assertEquals(returned, exercise())
        assertNull(exercise(accepted = false))
        assertEquals(listOf(2 to 501, 2 to 501), sideCalls)
        assertEquals(0, mainCalls)
    }

    @Test fun primaryOnlyAfterVerifiedOwnerAndInteraction() = runBlocking {
        val from = origin.copy(display = 0)
        val other = detour.copy(display = 0, interactions = 8)
        val back = returned.copy(display = 0, interactions = 8)
        assertEquals(back, exercise(source = from, page = other, after = back))
        assertNull(exercise(source = from, page = other.copy(interactions = 9), after = back))
        assertNull(exercise(source = from, page = other, live = null))
        assertEquals(1, mainCalls)
        assertTrue(sideCalls.isEmpty())
    }

    @Test fun missingOrChangedProvenanceNeverIssuesAKey() = runBlocking {
        for (bad in listOf(detour.copy(display = 0), detour.copy(display = -1), detour.copy(task = 40),
            detour.copy(owner = "foreign.app"), detour.copy(window = -1), detour.copy(window = 103),
            detour.copy(generation = 14), detour.copy(interactions = 8), detour.copy(connection = Any()))) {
            assertNull(exercise(page = bad))
        }
        assertNull(exercise(live = null))
        assertNull(exercise(live = detour.copy(window = 999)))
        assertNull(exercise(live = detour.copy(generation = 17)))
        assertNull(exercise(live = detour.copy(lastEvent = 151)))
        assertNull(exercise(valid = { false }))
        var current = true
        assertNull(exercise(valid = { current.also { current = false } }))
        assertTrue(sideCalls.isEmpty())
        assertEquals(0, mainCalls)
    }

    @Test fun timeoutOrUnrelatedWindowIsNeverAReturnReceipt() = runBlocking {
        for (after in listOf(null, detour, detour.copy(generation = 18),
            returned.copy(generation = 16), returned.copy(task = 41), returned.copy(owner = "other"),
            returned.copy(display = 0), returned.copy(window = 601), returned.copy(connection = Any()))) {
            assertNull(exercise(after = after))
        }
        assertEquals(9, sideCalls.size)
        assertEquals(0, mainCalls)
    }

    @Test fun rejectedKeyIsSpentAcrossPlanningRoundsAndHardLimitIsRetained() = runBlocking {
        val guard = ProtectedBack()
        assertNull(exercise(guard, limit = 0))
        assertNull(exercise(guard, accepted = false))
        assertNull(exercise(guard, page = detour.copy(window = 502)))
        assertEquals(returned, exercise(guard, key = "second"))
        assertEquals(returned, exercise(guard, key = "third"))
        assertNull(exercise(guard, key = "fourth"))
        assertEquals(3, sideCalls.size)
        assertEquals(0, mainCalls)
    }

    @Test fun neverInferAnExclusionFromThePageOrAnAmbiguousWish() {
        assertEquals("个人中心", ProtectedBack.excludedPage("打开通知设置，不要进入个人中心。"))
        assertNull(ProtectedBack.excludedPage("查看个人中心"))
        assertNull(ProtectedBack.excludedPage("不要进入个人中心，不准返回"))
        assertNull(ProtectedBack.excludedPage("不要进入个人中心，禁止后退"))
        assertNull(ProtectedBack.excludedPage("不要退出个人中心"))
        assertNull(ProtectedBack.excludedPage("不要打开首页；不要进入个人中心"))
        assertNull(ProtectedBack.excludedPage("页面提示禁止进入个人中心"))
    }

    @Test fun actualPrivacyClassifierDoesNotAuthorizeAnAdjacentPasswordOrPayment() {
        fun soft(vararg labels: String) = ProtectedBack.onlySoft(
            "个人中心", "个人中心", labels.toList(), labels.size - 1, PlanPrivacy::surfaceClass)
        assertTrue(soft("个人中心", "imei"))
        assertFalse(soft("个人中心", "imei", "请输入密码"))
        assertFalse(soft("个人中心", "imei", "支付确认"))
        assertFalse(soft("登录凭据", "imei"))
    }

    @Test fun oneOtherLabelCannotClearAProtectedOrIncompleteTree() {
        fun checkPage(vararg verdict: String, children: Int = verdict.size - 1, title: String? = "个人中心") =
            ProtectedBack.onlySoft("个人中心", title, verdict.toList(), children) { it }
        assertTrue(checkPage("", "OTHER"))
        assertFalse(checkPage("OTHER", "S1"))
        assertFalse(checkPage("OTHER", "S2"))
        assertFalse(checkPage("OTHER", "UNKNOWN"))
        assertFalse(checkPage("OTHER", children = 1))
        assertFalse(checkPage("OTHER", title = null))
        assertFalse(checkPage("OTHER", title = "其他"))
        assertFalse(checkPage(""))
    }

    @Test
    fun localSlotResolvesAndRedactsForCloud() {
        val resolved = LocalPrivateSlots.resolve("联系邮箱 {{slot:email}}") {
            if (it == "email") "user@example.com" else null
        }
        assertEquals("联系邮箱 user@example.com", resolved)
        val missing = LocalPrivateSlots.resolve("{{slot:unknown}}") { null }
        assertNull(missing)
        val cloud = LocalPrivateSlots.redactForCloud("已填 user@example.com", listOf("user@example.com"))
        assertFalse(cloud.contains("user@example.com"))
    }
}