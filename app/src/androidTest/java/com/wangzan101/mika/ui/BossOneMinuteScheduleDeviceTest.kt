package com.wangzan101.mika.ui

import android.app.UiAutomation
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Intent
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

/** Real local alarm, deterministic launch-only test driver, no model or BOSS UI clicks. */
@RunWith(AndroidJUnit4::class)
class BossOneMinuteScheduleDeviceTest {
    @Test fun localOneMinuteAlarmThenOpenBossWithoutSending() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val app = context.applicationContext as MikaApp
        val power = context.getSystemService(PowerManager::class.java)
        val lock = context.getSystemService(KeyguardManager::class.java)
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
            val limit = SystemClock.elapsedRealtime() + 85_000L
            while (SystemClock.elapsedRealtime() < limit &&
                conversations.turns(id).none { it.runId == "reminder:$key" }) SystemClock.sleep(200)
            assertEquals(1, conversations.turns(id).count { it.runId == "reminder:$key" })
            val triggeredAt = System.currentTimeMillis()
            assertTrue("Alarm cannot fire before due", triggeredAt >= due)
            Log.i("MikaAdbSmoke", "bossAlarmReceipt=$triggeredAt driftMs=" + (triggeredAt - due))
            assertTrue("Receipt verified; phone locked, no BOSS launch attempted", power.isInteractive && !lock.isDeviceLocked)
            inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).executeShellCommand(
                "am start -W -a " + Intent.ACTION_MAIN + " -c " + Intent.CATEGORY_LAUNCHER + " -n " + component.flattenToShortString()
            ).use { fd ->
                val out = android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().readText()
                assertTrue("BOSS launch not confirmed: " + out.take(240), out.contains("Status: ok"))
            }
            val foregroundBy = SystemClock.elapsedRealtime() + 4_000L
            var foreground = false
            while (SystemClock.elapsedRealtime() < foregroundBy) {
                if (inst.uiAutomation.rootInActiveWindow?.packageName?.toString() == target) {
                    foreground = true
                    break
                }
                SystemClock.sleep(200)
            }
            assertTrue("BOSS did not appear in foreground", foreground)
            Log.i("MikaAdbSmoke", "bossForeground=true externalActions=0")
        } finally {
            notices.cancel(key.hashCode())
            TriggerRuntime.remove(context, id)
            conversations.delete(id)
        }
    }
}
