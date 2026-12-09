package com.wangzan101.mika.ui

import android.app.KeyguardManager
import android.app.UiAutomation
import android.app.NotificationManager
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.core.trigger.TriggerDefinition
import com.wangzan101.mika.core.trigger.TriggerWindow
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.MikaPause
import com.wangzan101.mika.task.TriggerRuntime
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ScreenOffScheduleDeviceTest {
    @Test fun fixedReminderIsDeliveredBySystemAlarmWithDisplayOff() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val app = context.applicationContext as MikaApp
        val power = context.getSystemService(PowerManager::class.java)
        val lock = context.getSystemService(KeyguardManager::class.java)
        assertTrue("Secure lock not configured", lock.isDeviceSecure)
        val notices = context.getSystemService(NotificationManager::class.java)
        val now = System.currentTimeMillis()
        assumeTrue("Mika is busy or paused", !app.taskState.busy.value && !MikaPause.get(context).paused())
        assumeTrue("Mika has suspended schedules", !FeatureFlags.get(context).schedulesSuspended())
        assumeTrue("Avoid overlap with an existing schedule",
            TriggerRuntime.list(context).none { it.enabled && it.nextAtMs <= now + 100_000 })
        val id = "e2e-off-" + UUID.randomUUID()
        val originalInteractive = power.isInteractive
        val due = now + 18_000
        val key = TriggerWindow(id, due, due).key
        val message = "Mika screen-off ADB test (local reminder)"
        val conversations = ConversationStore.shared(context)
        val exact = TriggerRuntime.canScheduleExactly(context)
        try {
            TriggerRuntime.schedule(context, TriggerDefinition(id, id, message, due, reminderText = message))
            if (power.isInteractive) instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).executeShellCommand("input keyevent KEYCODE_SLEEP").close()
            val darkBy = SystemClock.elapsedRealtime() + 12_000
            while ((power.isInteractive || !lock.isDeviceLocked) && SystemClock.elapsedRealtime() < darkBy) SystemClock.sleep(150)
            assertFalse("Display did not enter sleep", power.isInteractive)
            assertTrue("Device did not lock", lock.isDeviceLocked)
            val end = SystemClock.elapsedRealtime() + if (exact) 42_000 else 72_000
            var delivered = false
            while (SystemClock.elapsedRealtime() < end) {
                assertFalse("Display woke before the reminder receipt", power.isInteractive)
                assertTrue("Device unlocked before reminder receipt", lock.isDeviceLocked)
                val turns = conversations.turns(id).count { it.runId == "reminder:" + key }
                val retired = TriggerRuntime.list(context).none { it.id == id }
                if (turns > 0 && retired) {
                    assertEquals("Reminder must have one saved receipt", 1, turns)
                    val notificationShown = notices.activeNotifications.any { it.id == key.hashCode() }
                    val delayMs = System.currentTimeMillis() - due
                    assertTrue("Reminder fired before due time", delayMs >= 0)
                    val window = requireNotNull(TriggerRuntime.deliveryReceipt(context, key))
                    assertEquals(id, window.planId)
                    assertEquals("reminder:$key", window.runId)
                    assertFalse(window.isInteractive)
                    assertTrue(window.isDeviceLocked)
                    assertTrue(window.actualTriggerTime >= due)
                    Log.i("MikaAdbSmoke", "kind=reminder PowerManager.isInteractive=${power.isInteractive} KeyguardManager.isDeviceLocked=${lock.isDeviceLocked} planId=$id triggeredAtMs=${window.actualTriggerTime} runId=reminder:$key receipts=$turns notificationShown=$notificationShown")
                    delivered = true
                    break
                }
                SystemClock.sleep(300)
            }
            assertTrue("System alarm did not deliver within test window; exact=" + exact, delivered)
        } finally {
            notices.cancel(key.hashCode())
            TriggerRuntime.remove(context, id)
            conversations.delete(id)
            if (originalInteractive && !power.isInteractive) {
                instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).executeShellCommand("input keyevent KEYCODE_WAKEUP").close()
            }
        }
    }
}
