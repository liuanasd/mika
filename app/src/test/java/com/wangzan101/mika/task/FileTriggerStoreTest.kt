package com.wangzan101.mika.task

import com.wangzan101.mika.core.trigger.ConditionNotify
import com.wangzan101.mika.core.trigger.TriggerDefinition
import com.wangzan101.mika.core.trigger.TriggerSource
import com.wangzan101.mika.core.trigger.TriggerWindowState
import com.wangzan101.mika.core.trigger.TriggerSnapshot
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FileTriggerStoreTest {
    @Test fun failedSidecarWriteKeepsPreviousScheduleInMemoryAndOnDisk() {
        assertInterruptedEditKeepsPreviousSchedule("triggers.json.conditions.tmp")
    }

    @Test fun failedPrimaryWriteKeepsPreviousScheduleInMemoryAndOnDisk() {
        assertInterruptedEditKeepsPreviousSchedule("triggers.json.tmp")
    }

    private fun assertInterruptedEditKeepsPreviousSchedule(blockedWrite: String) {
        val dir = Files.createTempDirectory("trigger-interrupted-edit").toFile()
        val file = File(dir, "triggers.json")
        val original = TriggerDefinition("multi", "thread", "remind", 1_000,
            calendarTime = "08:00", calendarZone = "UTC", calendarTimes = listOf("08:00", "12:30"))
        val edited = original.copy(nextAtMs = 2_000, calendarTimes = listOf("08:00", "20:00"))
        val store = FileTriggerStore(file)
        store.upsert(original)
        val blocker = File(dir, blockedWrite)
        assertTrue(blocker.mkdir())

        assertThrows(IOException::class.java) { store.edit(edited) }
        assertEquals(original, FileTriggerStore(file).get(original.id))
        assertEquals(original, store.get(original.id))

        assertTrue(blocker.delete())
        assertTrue(store.edit(edited))
        assertEquals(edited, FileTriggerStore(file).get(original.id))
    }

    @Test fun changingOnlyAnAdditionalClockCommitsWithIdenticalPrimaryContents() {
        val file = Files.createTempDirectory("trigger-times").resolve("triggers.json").toFile()
        val store = FileTriggerStore(file)
        val original = TriggerDefinition("multi", "thread", "remind", 1_000,
            calendarTime = "08:00", calendarZone = "UTC", calendarTimes = listOf("08:00", "12:30"))
        store.upsert(original)
        val primary = file.readText()
        val edited = original.copy(calendarTimes = listOf("08:00", "20:00"))

        assertTrue(store.edit(edited))
        assertEquals(primary, file.readText())
        assertEquals(edited, FileTriggerStore(file).get(original.id))
    }

    @Test fun multipleClocksSurviveClaimsAndReopenWithoutChangingLegacySchema() {
        val file = Files.createTempDirectory("trigger-times").resolve("triggers.json").toFile()
        val now = java.time.Instant.parse("2026-11-10T00:00:00Z").toEpochMilli()
        val store = FileTriggerStore(file)
        store.upsert(TriggerDefinition("multi", "thread", "remind", now,
            reminderText = "break", calendarTime = "08:00", calendarZone = "Asia/Shanghai",
            calendarTimes = listOf("08:00", "12:30", "20:00")))
        store.claimDue(now)
        val restored = FileTriggerStore(file)
        assertEquals(listOf("08:00", "12:30", "20:00"), restored.get("multi")!!.calendarClocks())
        assertEquals(java.time.Instant.parse("2026-11-10T04:30:00Z").toEpochMilli(), restored.get("multi")!!.nextAtMs)
        assertEquals(1, restored.windows().size)
        assertEquals(false, file.readText().contains("calendarTimes"))
        assertEquals("08:00", Json.decodeFromString<TriggerSnapshot>(file.readText()).triggers.single().calendarTime)
    }

    /** A readable legacy plan is evidence, not permission to bypass its missing restrictions. */
    private fun assertBlockedWithoutRewriting(file: File, id: String) {
        val sidecar = File(file.parentFile, file.name + ".conditions")
        val primary = file.readText()
        val extension = sidecar.takeIf { it.exists() }?.readText()
        val reopened = FileTriggerStore(file)
        assertNull(reopened.get(id))
        assertTrue(reopened.all().isEmpty())
        assertTrue(reopened.claimDue(60_000L).isEmpty())
        assertNull(reopened.claimNow(id, 60_000L))
        assertTrue(reopened.windows().isEmpty())
        assertThrows(IllegalStateException::class.java) {
            reopened.upsert(TriggerDefinition("new", "thread", "check", 1_000))
        }
        assertTrue(reopened.all().isEmpty())
        assertEquals(primary, file.readText())
        assertEquals(extension, sidecar.takeIf { it.exists() }?.readText())
        assertTrue(file.corruptCopies().isEmpty())
        assertTrue(sidecar.corruptCopies().isEmpty())
    }

    // Only the legacy decoder may fall back; the scheduler must not infer permission from it.
    @Test fun invalidOrStaleClockExtensionFallsBackToTheLegacyClock() {
        val file = Files.createTempDirectory("trigger-times").resolve("triggers.json").toFile()
        FileTriggerStore(file).upsert(TriggerDefinition("multi", "thread", "check", 1000,
            calendarTime = "08:00", calendarZone = "UTC", calendarTimes = listOf("08:00", "20:00")))
        val sidecar = File(file.parentFile, file.name + ".conditions")
        val valid = sidecar.readText()
        val clocks = listOf("08:00", "20:00")
        assertEquals(clocks, FileTriggerStore(file).get("multi")!!.calendarClocks())
        // Preserve the real primaryHash when corrupting individual fields. Otherwise these cases
        // would only exercise the missing-binding guard, not validation of the clock list.
        for (damaged in listOf(valid.replace("20:00", "bad"), valid.replace("08:00", "09:00"),
            """{"states":{"multi":{"calendarTimes":["08:00","20:00"]}}}""")) {
            assertTrue(damaged != valid)
            sidecar.writeText(damaged)
            assertBlockedWithoutRewriting(file, "multi")
            assertEquals(listOf("08:00"), Json.decodeFromString<TriggerSnapshot>(file.readText()).triggers.single().calendarClocks())
        }
        sidecar.writeText(valid)
        assertEquals(clocks, FileTriggerStore(file).get("multi")!!.calendarClocks())
    }

    @Test fun claimAndLedgerSurviveStoreReopen() {
        val file = Files.createTempDirectory("trigger-test").resolve("triggers.json").toFile()
        val first = FileTriggerStore(file)
        first.upsert(TriggerDefinition("hourly", "thread", "check", 1_000, 1_000))
        first.claimDue(3_100)
        val restored = FileTriggerStore(file)
        assertEquals(4_000L, restored.get("hourly")!!.nextAtMs)
        assertEquals(2L, restored.windows().single().missedIntervals)
        assertEquals(TriggerWindowState.Claimed, restored.windows().single().state)
        assertEquals(emptyList<Any>(), restored.claimDue(3_100))
    }

    @Test fun reminderAndCalendarSettingsSurviveStoreReopen() {
        val file = Files.createTempDirectory("trigger-test").resolve("triggers.json").toFile()
        FileTriggerStore(file).upsert(TriggerDefinition("daily", "thread", "remind", 1_000,
            reminderText = "该喝水了", calendarTime = "09:00", calendarZone = "Asia/Shanghai",
            calendarDays = listOf(1, 5)))
        val restored = FileTriggerStore(file).get("daily")!!
        assertEquals("该喝水了", restored.reminderText)
        assertEquals("09:00", restored.calendarTime)
        assertEquals(listOf(1, 5), restored.calendarDays)
    }

    @Test fun conditionStateSurvivesStoreReopen() {
        val file = Files.createTempDirectory("trigger-test").resolve("triggers.json").toFile()
        FileTriggerStore(file).upsert(TriggerDefinition("price", "thread", "告诉我", 1_000, conditionGoal = "降价超过 50",
            notifyWhen = ConditionNotify.EachTimeMet, cooldownMs = 60_000, lastValue = "¥680",
            baselineValue = "¥700", baselineAtMs = 10, lastFiredAtMs = 10))
        val restored = FileTriggerStore(file).get("price")!!
        assertEquals(ConditionNotify.EachTimeMet, restored.notifyWhen)
        assertEquals(60_000L, restored.cooldownMs)
        assertEquals("¥680", restored.lastValue)
        assertEquals("¥700", restored.baselineValue)
        assertEquals(10L, restored.baselineAtMs)
        assertEquals(10L, restored.lastFiredAtMs)
    }

    // 来源属于扩展状态:存进 sidecar,不写进主文件,旧版严格解码仍能读整份计划。
    @Test fun preauthorizedCallNumberSurvivesReopenWithoutEnteringTheMainFile() {
        val file = Files.createTempDirectory("trigger-preauth").resolve("triggers.json").toFile()
        FileTriggerStore(file).upsert(TriggerDefinition("call", "thread", "打电话", 1_000, preauthorizedCallNumber = "+12025550123"))

        assertEquals("+12025550123", FileTriggerStore(file).get("call")!!.preauthorizedCallNumber)
        assertEquals(false, file.readText().contains("preauthorized"))
        Json.decodeFromString<TriggerSnapshot>(file.readText())
    }

    @Test fun sourceSurvivesStoreReopenWithoutEnteringTheMainFile() {
        val file = Files.createTempDirectory("trigger-source").resolve("triggers.json").toFile()
        val store = FileTriggerStore(file)
        store.upsert(TriggerDefinition("ext", "thread", "检查", 1_000, source = TriggerSource.External))
        store.upsert(TriggerDefinition("mine", "thread", "提醒", 2_000, reminderText = "喝水", source = TriggerSource.User))

        val restored = FileTriggerStore(file)
        assertEquals(TriggerSource.External, restored.get("ext")!!.source)
        assertEquals(TriggerSource.User, restored.get("mine")!!.source)

        assertEquals(false, file.readText().contains("source"))
        Json.decodeFromString<TriggerSnapshot>(file.readText())
    }

    // 旧版主档仍可严格解码；扩展限制无法核对时不能直接认领或写回。
    @Test fun planFileFromBeforeConditionStateStillLoads() {
        val file = Files.createTempDirectory("trigger-test").resolve("triggers.json").toFile()
        file.writeText("""{"triggers":[{"id":"old","threadId":"thread","goal":"告诉我","nextAtMs":1000,"conditionGoal":"下雨","lastConditionMet":true}],"windows":[]}""")
        val restored = Json.decodeFromString<TriggerSnapshot>(file.readText()).triggers.single()
        assertEquals("old", restored.id)
        assertBlockedWithoutRewriting(file, restored.id)
        assertEquals(true, restored.lastConditionMet)
        assertEquals(ConditionNotify.BecomesMet, restored.notifyWhen)
        assertEquals(null, restored.baselineValue)
        assertEquals(emptyList<File>(), file.corruptCopies())
    }

    @Test fun oldReaderCanStillReadEveryPlanAfterConditionStateIsSaved() {
        val file = Files.createTempDirectory("trigger-test").resolve("triggers.json").toFile()
        val store = FileTriggerStore(file)
        store.upsert(TriggerDefinition("fixed", "thread", "提醒", 1_000, reminderText = "喝水"))
        store.upsert(TriggerDefinition("price", "thread", "告诉我", 2_000, conditionGoal = "降价",
            notifyWhen = ConditionNotify.EachTimeMet, cooldownMs = 60_000, baselineValue = "¥700"))

        // 用旧版同样的严格解码读取主文件；扩展字段必须只在 sidecar 中，不能让旧版清空全部计划。
        val oldSchema = Json.decodeFromString<TriggerSnapshot>(file.readText())
        assertEquals(setOf("fixed", "price"), oldSchema.triggers.map { it.id }.toSet())
        assertEquals(false, file.readText().contains("baselineValue"))
        assertEquals(ConditionNotify.EachTimeMet, FileTriggerStore(file).get("price")!!.notifyWhen)
    }

    @Test fun executionWindowsSurviveEditsAndReopenWithoutChangingLegacySchema() {
        val file = Files.createTempDirectory("trigger-window").resolve("triggers.json").toFile()
        val store = FileTriggerStore(file)
        val original = TriggerDefinition("windowed", "thread", "check", 1_000)
        store.upsert(original)
        val primary = file.readText()
        val edited = original.copy(
            executionWindowZone = "Asia/Shanghai",
            executionWindows = listOf(com.wangzan101.mika.core.trigger.ExecutionWindow(22 * 60, 2 * 60)),
        )

        assertTrue(store.edit(edited))
        assertEquals(primary, file.readText())
        assertEquals(edited, FileTriggerStore(file).get(original.id))
        assertEquals(false, file.readText().contains("executionWindow"))
        Json.decodeFromString<TriggerSnapshot>(file.readText())
    }

    @Test fun damagedExecutionWindowExtensionDoesNotDamageMainPlans() {
        val file = Files.createTempDirectory("trigger-window").resolve("triggers.json").toFile()
        val original = TriggerDefinition("windowed", "thread", "check", 1_000,
            executionWindowZone = "Asia/Shanghai",
            executionWindows = listOf(com.wangzan101.mika.core.trigger.ExecutionWindow(1320, 120)))
        FileTriggerStore(file).upsert(original)
        val sidecar = File(file.parentFile, file.name + ".conditions")
        val valid = sidecar.readText()
        sidecar.writeText(valid.replace("Asia/Shanghai", "not/a zone"))
        assertBlockedWithoutRewriting(file, original.id)
        assertEquals(original.id, Json.decodeFromString<TriggerSnapshot>(file.readText()).triggers.single().id)
        sidecar.writeText(valid)
        assertEquals(original, FileTriggerStore(file).get(original.id))
    }

    @Test fun damagedConditionSidecarDoesNotDamageMainPlans() {
        val file = Files.createTempDirectory("trigger-test").resolve("triggers.json").toFile()
        FileTriggerStore(file).upsert(TriggerDefinition("fixed", "thread", "提醒", 1_000, reminderText = "喝水"))
        val sidecar = File(file.parentFile, file.name + ".conditions")
        val valid = sidecar.readText()
        sidecar.writeText("not json")
        assertBlockedWithoutRewriting(file, "fixed")
        assertEquals("fixed", Json.decodeFromString<TriggerSnapshot>(file.readText()).triggers.single().id)
        sidecar.writeText(valid)
        val restored = FileTriggerStore(file)
        assertEquals("fixed", restored.all().single().id)
        assertEquals("fixed", restored.claimDue(1_000).single().triggerId)
        assertTrue(FileTriggerStore(file).claimDue(1_000).isEmpty())
    }
}
