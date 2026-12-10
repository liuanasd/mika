package com.wangzan101.mika.core.learn.memory

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ThreeTierMemoryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun l2AppExperiencePersistsAcrossTasksAndRespectsCharBudget() {
        val file = File(tmp.root, "l2_app_experiences.json")

        // Task 1 writes L2 experience for com.android.settings
        val store1 = AppExperienceStore(file, clock = { 1000L })
        store1.recordAppVisit(
            packageName = "com.android.settings",
            popupDismissHint = "Tap 'Cancel' on update prompt",
            avoidElementHint = "Avoid tapping non-clickable header banner",
            trajectoryId = "traj_settings_01",
            nowMs = 1000L,
        )

        // Task 2 reloads from disk (simulating process restart / next task)
        val store2 = AppExperienceStore(file, clock = { 2000L })
        val entry = store2.get("com.android.settings")
        assertNotNull(entry)
        assertEquals(1, entry!!.visitCount)
        assertEquals(listOf("traj_settings_01"), entry.linkedTrajectoryIds)

        val injected = store2.renderForInjection("com.android.settings", maxChars = 400)
        assertNotNull(injected)
        assertTrue(injected!!.contains("com.android.settings"))
        assertTrue(injected.contains("traj_settings_01"))
        assertTrue(injected.length <= 400)

        // Strict character budget enforcement
        val tight = store2.renderForInjection("com.android.settings", maxChars = 60)
        assertNotNull(tight)
        assertTrue(tight!!.length <= 60)

        // Unknown package returns null (on-demand only)
        assertNull(store2.renderForInjection("com.unknown.app"))
    }

    @Test
    fun l3GenericFactsStartEmptyPersistAcrossRestartsAndRecallByQuery() {
        val file = File(tmp.root, "l3_generic_facts.json")

        // Empty by default, zero business hardcoding
        val emptyStore = GenericFactMemoryStore(file, clock = { 1000L })
        assertEquals(0, emptyStore.count())
        assertNull(emptyStore.renderRelevant("any query"))

        // Write generic cross-app user preferences
        emptyStore.put("preferred_language", "zh-CN", tags = listOf("locale", "language"), nowMs = 1000L)
        emptyStore.put("home_city", "Shanghai", tags = listOf("location", "weather"), nowMs = 1001L)

        // Reload in new store instance (cross-task persistence)
        val reloaded = GenericFactMemoryStore(file, clock = { 2000L })
        assertEquals(2, reloaded.count())
        assertEquals("Shanghai", reloaded.get("home_city")?.value)

        val hits = reloaded.search("check weather in location")
        assertTrue(hits.any { it.key == "home_city" })

        val rendered = reloaded.renderRelevant("language preference", maxChars = 200)
        assertNotNull(rendered)
        assertTrue(rendered!!.contains("preferred_language"))
        assertTrue(rendered.length <= 200)

        assertTrue(reloaded.delete("home_city"))
        assertEquals(1, GenericFactMemoryStore(file).count())
    }
}
