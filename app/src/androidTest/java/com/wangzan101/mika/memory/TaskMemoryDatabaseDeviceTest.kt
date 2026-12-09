package com.wangzan101.mika.memory

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.settings.AesGcmKeyCipher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import javax.crypto.spec.SecretKeySpec

/** Isolated test-package database, no production data or outbound calls. */
@RunWith(AndroidJUnit4::class)
class TaskMemoryDatabaseDeviceTest {
    private fun isolated(test: (TaskMemoryDatabase) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().context
        val name = "agent_task_memory.db"
        context.deleteDatabase(name)
        val cipher = AesGcmKeyCipher { SecretKeySpec(ByteArray(16) { it.toByte() }, "AES") }
        val db = TaskMemoryDatabase(context, cipher)
        try {
            test(db)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun verifiedSelectorsAndProjectedPreferencesAreScopedAndRemovable() = isolated { db ->
        val selector = "com.example:id/next"
        val key = TaskMemoryDatabase.MapKey("com.example", "1", "page", selector)
        db.recordSelectorSuccess(key, false, true, 1)
        assertTrue(db.startupSelectors("com.example", "1").isEmpty())
        db.recordSelectorSuccess(key, true, true, 2)
        assertEquals(listOf(selector), db.startupSelectors("com.example", "1"))
        assertTrue(db.startupSelectors("com.example", "2").isEmpty())
        db.recordSelectorFailure(key, true, 3)
        assertEquals(listOf(selector), db.startupSelectors("com.example", "1"))
        db.recordSelectorFailure(key, true, 4)
        assertTrue(db.startupSelectors("com.example", "1").isEmpty())

        db.putPreference("global", "manual", "Prefer quiet mode", "manual", 0.8, null)
        db.replaceProjectedPreferences("derived:test", listOf("Prefer brief messages", "Prefer Celsius"))
        assertEquals(listOf("Prefer brief messages", "Prefer Celsius"), db.scopedPreferences("derived:test", 5))
        db.replaceProjectedPreferences("derived:test", listOf("Prefer Celsius"))
        assertEquals(listOf("Prefer Celsius"), db.scopedPreferences("derived:test", 6))
        assertEquals(listOf("Prefer quiet mode"), db.scopedPreferences("global", 6))
    }

    @Test fun walSurvivesClearingPreferencesAndNeverReplaysAnUnknownDispatch() = isolated { db ->
        val key = "a".repeat(64)
        assertTrue(db.prepareAction(key, "run-1", "submit", key, 1))
        assertTrue(db.claimAction(key, "run-1", 2))
        assertFalse(db.claimAction(key, "run-1", 3))
        assertTrue(db.finishAction(key, "run-1", null, 4))
        db.clearLearnedData()
        assertFalse(db.prepareAction(key, "run-2", "submit", key, 5))
        assertFalse(db.claimAction(key, "run-1", 6))
    }
}
