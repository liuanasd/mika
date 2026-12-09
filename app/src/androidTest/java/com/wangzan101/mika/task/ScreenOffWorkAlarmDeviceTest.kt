package com.wangzan101.mika.task

import android.app.KeyguardManager
import android.app.UiAutomation
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.DeviceTaskState
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.core.model.ModelSession
import com.wangzan101.mika.core.trigger.TriggerDefinition
import com.wangzan101.mika.core.trigger.TriggerWindow
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.MikaPause
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ScreenOffWorkAlarmDeviceTest {
    @Test fun screenOffSystemAlarmStartsRealTaskServiceWithOfflineModel() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val app = context.applicationContext as MikaApp
        val power = context.getSystemService(PowerManager::class.java)
        val lock = context.getSystemService(KeyguardManager::class.java)
        assertTrue("Secure lock not configured", lock.isDeviceSecure)
        assertTrue("Mika is busy or paused", !app.taskState.busy.value && !MikaPause.get(context).paused())
        assertFalse("Schedules are suspended", FeatureFlags.get(context).schedulesSuspended())
        val due = System.currentTimeMillis() + 20_000L
        assertTrue("Avoid overlap with a real schedule",
            TriggerRuntime.list(context).none { it.enabled && it.nextAtMs <= due + 90_000L })
        val id = "e2e-screen-off-work-" + UUID.randomUUID()
        val conversations = ConversationStore.shared(context)
        val key = TriggerWindow(id, due, due).key
        val env = TaskEnvironment.of(context)
        val oldFactory = env.modelFactory
        val model = ScriptedModel()
        val marker = "SCREEN_OFF_WORK_OK"
        model.answer(marker) // No UI operations, tool calls or network requests.
        val wasInteractive = power.isInteractive
        try {
            env.modelFactory = { _, session -> if (session == ModelSession.of(id)) model else null }
            val receipt = TriggerRuntime.schedule(context, TriggerDefinition(id, id, "Return only $marker without opening any app.", due))
            assertTrue("System did not arm an exact alarm", receipt.onTime && !receipt.suspended)
            if (power.isInteractive) inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).executeShellCommand("input keyevent KEYCODE_SLEEP").close()
            val darkBy = SystemClock.elapsedRealtime() + 12_000L
            while ((power.isInteractive || !lock.isDeviceLocked) && SystemClock.elapsedRealtime() < darkBy) SystemClock.sleep(100)
            assertFalse("Display did not sleep", power.isInteractive)
            assertTrue("Device did not lock", lock.isDeviceLocked)
            val end = SystemClock.elapsedRealtime() + 70_000L
            while (SystemClock.elapsedRealtime() < end) {
                assertFalse("Display woke during background work", power.isInteractive)
                assertTrue("Device unlocked during background work", lock.isDeviceLocked)
                val records = app.runStore.all().filter { it.triggerWindowKey == key }
                assertTrue("A scheduled window may only start one run", records.size <= 1)
                if (records.singleOrNull()?.reply?.contains(marker) == true) {
                    assertTrue("Task result occurred before due", System.currentTimeMillis() >= due)
                    val window = TriggerRuntime.deliveryReceipt(context, key)
                    if (window == null) { SystemClock.sleep(250); continue }
                    assertEquals(id, window.planId)
                    assertEquals(records.single().id, window.runId)
                    assertFalse(window.isInteractive)
                    assertTrue(window.isDeviceLocked)
                    assertTrue(window.actualTriggerTime >= due)
                    Log.i("MikaAdbSmoke", "kind=work PowerManager.isInteractive=${power.isInteractive} KeyguardManager.isDeviceLocked=${lock.isDeviceLocked} planId=$id triggeredAtMs=${window.actualTriggerTime} runId=${records.single().id} receipts=1 result=$marker")
                    return
                }
                SystemClock.sleep(250)
            }
            error("No offline task result while screen-off; schedule=" +
                TriggerRuntime.snapshot(context).windows.singleOrNull { it.key == key }?.let { "${it.state} / ${it.reason}" } +
                ", task states=" + DeviceTaskState.runs.value.filter { it.conversationId == id }.map { it.state.value::class.simpleName })
        } finally {
            DeviceTaskState.runs.value.firstOrNull { it.conversationId == id }?.let { TaskService.cancel(context, it.key) }
            TriggerRuntime.remove(context, id)
            conversations.delete(id)
            env.modelFactory = oldFactory
            if (wasInteractive && !power.isInteractive)
                inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).executeShellCommand("input keyevent KEYCODE_WAKEUP").close()
        }
    }
}
