package com.wangzan101.mika.ui

import android.app.UiAutomation
import android.app.KeyguardManager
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
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Tests one-minute receipt under secure lock without redirecting to BOSS or sending. */
@RunWith(AndroidJUnit4::class)
class BossOneMinuteScheduleDeviceTest {
    @Test fun localOneMinuteAlarmRecordsReceiptWhileLockedWithoutLaunchingBoss() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val app = context.applicationContext as MikaApp
        val power = context.getSystemService(PowerManager::class.java)
        val lock = context.getSystemService(KeyguardManager::class.java)
        assertTrue("Secure lock not configured", lock.isDeviceSecure)
        val wasInteractive = power.isInteractive
        val notices = context.getSystemService(NotificationManager::class.java)
        val target = "com.hpbr.bosszhipin"
        assertTrue("Mika is busy or paused", !app.taskState.busy.value && !MikaPause.get(context).paused())
        assertFalse("Schedules are suspended", FeatureFlags.get(context).schedulesSuspended())
        val launch = context.packageManager.getLaunchIntentForPackage(target)
            ?: error("BOSS launch activity not found")
        // Resolve before saving, and never substitute an arbitrary external intent.
        val component = requireNotNull(launch.component)
        assertEquals(target, component.packageName)
        val id = "e2e-boss-" + UUID.randomUUID()
        val conversations = ConversationStore.shared(context)
        val now = System.currentTimeMillis()
        val due = now + 60_000L
        assertTrue("Avoid overlap with a real schedule",
            TriggerRuntime.list(context).none { it.enabled && it.nextAtMs <= due + 30_000L })
        val key = TriggerWindow(id, due, due).key
        val note = "Mika one-minute BOSS launch smoke test; no external communication"
        try {
            val receipt = TriggerRuntime.schedule(context, TriggerDefinition(id, id, note, due, reminderText = note))
            assertTrue("Android did not arm the exact alarm", receipt.onTime && !receipt.suspended)
            assertEquals(due, TriggerRuntime.list(context).single { it.id == id }.nextAtMs)
            Log.i("MikaAdbSmoke", "bossAlarmSaved=$now due=$due delayMs=60000")
            if (power.isInteractive) inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
                .executeShellCommand("input keyevent KEYCODE_SLEEP").close()
            val lockedBy = SystemClock.elapsedRealtime() + 12_000L
            while ((power.isInteractive || !lock.isDeviceLocked) && SystemClock.elapsedRealtime() < lockedBy) SystemClock.sleep(100)
            assertFalse("Display did not sleep", power.isInteractive)
            assertTrue("Device is not securely locked", lock.isDeviceLocked)
            val limit = SystemClock.elapsedRealtime() + 85_000L
            while (SystemClock.elapsedRealtime() < limit &&
                conversations.turns(id).none { it.runId == "reminder:$key" }) {
                assertFalse("Display woke before receipt", power.isInteractive)
                assertTrue("Device unlocked before receipt", lock.isDeviceLocked)
                SystemClock.sleep(200)
            }
            assertEquals(1, conversations.turns(id).count { it.runId == "reminder:$key" })
            assertFalse("Display woke at receipt", power.isInteractive)
            assertTrue("Device unlocked at receipt", lock.isDeviceLocked)
            val window = requireNotNull(TriggerRuntime.deliveryReceipt(context, key))
                    assertEquals(id, window.planId)
                    assertEquals("reminder:$key", window.runId)
                    assertFalse(window.isInteractive)
                    assertTrue(window.isDeviceLocked)
            assertTrue("Alarm cannot fire before due", window.actualTriggerTime >= due)
            Log.i("MikaAdbSmoke", "kind=boss_schedule PowerManager.isInteractive=${power.isInteractive} KeyguardManager.isDeviceLocked=${lock.isDeviceLocked} planId=$id triggeredAtMs=${window.actualTriggerTime} runId=reminder:$key receipts=1 bossLaunchAttempted=false")
        } finally {
            notices.cancel(key.hashCode())
            TriggerRuntime.remove(context, id)
            conversations.delete(id)
            if (wasInteractive && !power.isInteractive) inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
                .executeShellCommand("input keyevent KEYCODE_WAKEUP").close()
        }
    }
}
