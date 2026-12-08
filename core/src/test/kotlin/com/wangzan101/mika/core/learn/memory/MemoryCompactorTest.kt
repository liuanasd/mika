package com.wangzan101.mika.core.learn.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryCompactorTest {
    private class InMemoryPersistence(var items: List<MemoryItem> = emptyList()) : MemoryPersistence {
        override fun load() = items
        override fun save(items: List<MemoryItem>) {
            this.items = items
        }
    }

    private fun src(atMs: Long = 1_000L) = MemorySource(type = "user_said", quote = "测试原话", atMs = atMs)

    @Test
    fun compactMergesDuplicatesAndPrunesStaleWhilePreservingPinned() {
        val nowMs = 100L * 86_400_000L
        val staleOld = 1L * 86_400_000L
        val recent = 98L * 86_400_000L
        val p = InMemoryPersistence(
            listOf(
                MemoryItem("m1", MemoryKind.preference, "点外卖优先选无糖少冰", listOf("外卖"), src(recent), MemoryStatus.active, pinned = false, createdAt = recent, updatedAt = recent, useCount = 1),
                MemoryItem("m2", MemoryKind.preference, "点外卖优先选无糖少冰不要香菜", listOf("香菜"), src(recent), MemoryStatus.active, pinned = false, createdAt = recent, updatedAt = recent + 100, useCount = 3),
                MemoryItem("m3", MemoryKind.fact, "一条很久以前的过期临时事实", listOf("过期"), src(staleOld), MemoryStatus.active, pinned = false, createdAt = staleOld, updatedAt = staleOld, useCount = 0),
                MemoryItem("m4", MemoryKind.fact, "用户关键置顶地址不能被裁剪", listOf("置顶"), src(staleOld), MemoryStatus.active, pinned = true, createdAt = staleOld, updatedAt = staleOld, useCount = 0),
                MemoryItem("m5", MemoryKind.fact, "最近经常使用的工作习惯", listOf("工作"), src(recent), MemoryStatus.active, pinned = false, createdAt = staleOld, updatedAt = recent, lastUsedAt = recent, useCount = 8),
            ),
        )
        val store = MemoryStore(p, clock = { nowMs }, ids = { "id_${System.nanoTime()}" }, limit = 4)
        val report = store.compactNow(targetMax = 3).getOrThrow()
        assertEquals(5, report.beforeCount)
        assertTrue(report.mergedDuplicates >= 1)
        assertTrue(report.prunedStale >= 1)
        assertEquals(3, report.afterCount)
        val keptIds = store.items.value.map { it.id }.toSet()
        assertTrue("Pinned item must never be pruned", "m4" in keptIds)
        assertTrue("Frequently used recent item must be retained", "m5" in keptIds)
        val mergedPref = store.items.value.first { it.kind == MemoryKind.preference }
        assertEquals(4, mergedPref.useCount)
        assertTrue(mergedPref.keywords.containsAll(listOf("外卖", "香菜")))
    }

    @Test
    fun memoryIndexBoostsFrequentlyReusedAndRecentItems() {
        val nowMs = 100L * 86_400_000L
        val oldMs = 10L * 86_400_000L
        val freshMs = 99L * 86_400_000L
        val cold = MemoryItem("cold", MemoryKind.preference, "订咖啡喜欢冰美式", listOf("咖啡", "美式"), src(oldMs), MemoryStatus.active, createdAt = oldMs, updatedAt = oldMs, useCount = 0)
        val hot = MemoryItem("hot", MemoryKind.preference, "订咖啡习惯点冰美式", listOf("咖啡", "美式"), src(freshMs), MemoryStatus.active, createdAt = oldMs, updatedAt = freshMs, lastUsedAt = freshMs, useCount = 12)
        val hits = MemoryIndex(listOf(cold, hot)).search("帮我订一杯咖啡美式", limit = 2, nowMs = nowMs)
        assertEquals(listOf("hot", "cold"), hits.map { it.first.id })
    }

    @Test
    fun taskMemoryIndexMatchesTokenizedChineseQueries() {
        val tasks = listOf(
            TaskMemory("t1", "用高德地图查去机场路线", "全程约35分钟", listOf("com.autonavi.minimap"), emptyList(), 1_000L, emptyList()),
            TaskMemory("t2", "去京东比价买机械键盘", "已找到自营最低价", listOf("com.jingdong.app.mall"), emptyList(), 2_000L, emptyList()),
        )
        val hits = TaskMemoryIndex(tasks).search("帮我用高德查一下怎么去机场", null, null, 3)
        assertEquals(listOf("t1"), hits.map { it.id })
    }
}
