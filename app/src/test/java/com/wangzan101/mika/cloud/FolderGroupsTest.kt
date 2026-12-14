package com.wangzan101.mika.cloud

import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.settings.FeatureFlagsCapsuleTest.MemoryPrefs
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyPairGenerator
import java.security.Signature

class FolderGroupsTest {
    @get:Rule val temp = TemporaryFolder()
    private val task = "task_" + "b".repeat(32)
    private val goal = "在我选的目录中新建2组空文件夹，分别1个、2个"
    private val journal = PlanJournal(MemoryPrefs())
    private val scope = "test"

    @Test fun onlyExplicitBoundedGroupsTakeThePicker() {
        assertEquals(listOf(1, 2), folderGroups(goal))
        assertEquals(listOf(1, 2), folderGroups("帮我在我选择的文件夹里创建两组空文件夹，分别为一个、两个。"))
        assertTrue(picksFolder("在我选的目录中新建2个空文件夹"))
        assertNull(folderCount(goal))
        assertFalse(picksFolder("不要$goal"))
        listOf(goal + "并发消息", goal.replace("2组", "3组"), goal.replace("2个", "8个"),
            goal.replace("1个", "0个"), goal + DISPLAY_AMENDMENT + "取消第1组").forEach {
            assertTrue(isGroupedFolderWish(it))
            assertFalse(picksFolder(it))
        }
    }

    @Test fun editsKeepOwnersAndTombstonesAndNeverRelabelTheFirstReceipt() {
        val first = FolderBatch.from(goal)!!.observed()
        val changed = first.revise("第2组改为1个")!!.revise("再加1组2个")!!.revise("取消第2组")!!
        assertEquals(4, changed.revision)
        assertEquals(first.goals.map { it.id }, changed.goals.take(2).map { it.id })
        assertEquals(3, changed.goals.distinctBy { it.id }.size)
        assertEquals(listOf(first.goals[0].id), changed.owners)
        assertEquals("第1组 1/1、第2组 已取消、第3组 0/2", changed.summary)
        assertEquals(changed.goals[2], changed.next)
        assertEquals("PARTIAL_DONE", changed.verdict)
        assertEquals("VERIFIED_DONE", changed.observed().observed().verdict)
        listOf("取消第1组", "取消第2组", "第2组改为1个", "第3组改为3个", "再加1组6个", "删掉之前的").forEach {
            assertNull(changed.revise(it))
        }
        val active = FolderBatch.from(goal.replace("1个", "3个"))!!.observed().observed()
        assertEquals("FALSE_DONE", active.verdict)
        assertNull(active.revise("第1组改为1个"))
        assertEquals("PARTIAL_DONE", active.revise("第1组改为2个")!!.verdict)
        val cancelled = FolderBatch.from(goal)!!.revise("取消第1组")!!.revise("取消第2组")!!
        assertEquals("CANCELLED", cancelled.verdict)
        assertNull(cancelled.revise("再加1组1个"))
    }

    @Test fun anEditWindowIsOneShotAndCannotInferConsentFromTimeout() = runTest {
        val batch = FolderBatch.from(goal)!!
        val auto = FolderEditWindow(batch)
        assertFalse(auto.submit(SETTLE_GROUPS))
        assertNull(auto.await { true })
        assertFalse(auto.hold())
        val edit = FolderEditWindow(batch)
        assertNotEquals(auto.id, edit.id)
        assertTrue(edit.hold())
        assertFalse(edit.submit("删除已有文件夹"))
        assertTrue(edit.submit("取消第2组"))
        assertEquals("取消第2组", edit.await { true })
        assertFalse(edit.submit(SETTLE_GROUPS))
        val expired = FolderEditWindow(batch)
        assertTrue(expired.hold())
        assertTrue(runCatching { expired.await { true } }.isFailure)
        assertFalse(expired.submit(null))
        val stopped = FolderEditWindow(batch)
        assertTrue(stopped.hold())
        assertTrue(runCatching { stopped.await { false } }.isFailure)
    }

    // Adversarial transport for rejection paths. The provider is a real temporary directory.
    private var current = true
    private val sent = mutableListOf<JsonObject>()
    private var adjust: (JsonObject) -> JsonObject = { it }
    private val key = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()

    private suspend fun execute(tree: TemporaryTree, id: String = task,
        edit: (suspend (FolderBatch) -> String?)? = { if (it.owners.isNotEmpty()) SETTLE_GROUPS else null },
    ): FolderBatch {
        var ticket = 0
        var step = 0
        var cp = ""
        var action = ""
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val raw = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            assertFalse(raw.contains(tree.identity) || raw.contains("Mika-"))
            val input = Json.parseToJsonElement(raw).jsonObject
            sent.add(input)
            val body = buildJsonObject {
                put("task_id", id); put("goal_revision_id", 1)
                if ("state" in input) {
                    assertEquals(JsonPrimitive(action), input["action_id"])
                    put("checkpoint_mode", "RECEIPT"); put("state", "RUNNING")
                } else {
                    val f = input.getValue("folder_v1").jsonObject
                    assertEquals(JsonPrimitive(GROUP_MODE), f["mode"])
                    val owners = f.getValue("owners").jsonArray
                    assertEquals(owners.size, f.getValue("objects").jsonArray.size)
                    assertEquals(input["step"], JsonPrimitive(owners.size + 1))
                    put("outcome_mode", GROUP_MODE)
                    if (f["operation"] == JsonPrimitive("settle")) {
                        assertFalse("receipt" in input)
                        assertEquals(JsonPrimitive(action), f["pending"])
                        put("checkpoint_mode", "TERMINAL")
                        put("state", if (owners.isEmpty()) "FALSE_DONE" else "PARTIAL_DONE")
                    } else {
                        assertEquals(JsonPrimitive("next"), f["operation"])
                        step = owners.size + 1
                        val suffix = (++ticket).toString().padStart(32, '0')
                        cp = "cp_$suffix"
                        action = "act_$suffix"
                        put("action_id", action); put("action_type", "saf_mkdir_v1"); put("ttl_ms", 60_000)
                        put("frame_id", input.getValue("frame_id")); put("folder_root", f.getValue("root"))
                        put("subgoal_id", f.getValue("goals").jsonArray[owners.size].jsonObject.getValue("id"))
                        put("learning_allowed", false); put("reuse_allowed", false)
                    }
                }
                put("step", step); put("checkpoint_id", cp)
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("test")
                .body(adjust(body).toString().toResponseBody("application/json".toMediaType())).build()
        }.build()
        val runner = FolderOutcome(tree, journal, CloudApi("local", 89, { "unit" }, http = http),
            { bytes -> Signature.getInstance("SHA256withECDSA").run { initSign(key.private); update(bytes); sign() } },
            { current }, { 1_000L }, edit)
        return requireNotNull(runner.execute(id, scope, goal, "com.wangzan101.mika.dev", "89") {})
    }

    @Test fun missingLocalOrRemoteCapabilityAndWrongGroupNeverFallBack() = runTest {
        val tree = TemporaryTree(temp.root.toPath())
        assertTrue(runCatching { execute(tree, edit = null) }.isFailure)
        assertTrue(sent.isEmpty())
        for (field in listOf("outcome_mode", "subgoal_id", "goal_revision_id", "checkpoint_id")) {
            adjust = { JsonObject(it - field) }
            assertTrue(runCatching { execute(tree) }.isFailure)
        }
        adjust = { JsonObject(it + ("subgoal_id" to JsonPrimitive("sg_" + "0".repeat(32)))) }
        assertTrue(runCatching { execute(tree) }.isFailure)
        assertEquals(5, sent.size)
        assertEquals(0, tree.calls)
        assertFalse(journal.unresolved(scope, task))
    }

    @Test fun partialRequiresReceiptAndIndependentCheckInsteadOfSecondPermit() = runTest {
        val tree = TemporaryTree(temp.root.toPath())
        val result = execute(tree)
        assertEquals("PARTIAL_DONE", result.verdict)
        assertTrue(result.finalMessage.contains("第1组 1/1、第2组 0/2"))
        assertEquals(1, tree.calls)
        assertTrue(tree.empty(tree.listChildren().single().id))
        assertEquals(4, sent.size)
        assertEquals(1, sent.count { "state" in it })
        assertEquals(JsonPrimitive("VERIFIED"), sent[2].getValue("receipt").jsonObject["result"])
        val before = sent[2].getValue("folder_v1").jsonObject
        val after = sent[3].getValue("folder_v1").jsonObject
        for (k in listOf("owners", "goals", "objects", "root")) assertEquals(before[k], after[k])
        assertNotEquals(sent[2]["frame_id"], sent[3]["frame_id"])
        assertNotEquals(before["signature"], after["signature"])
        assertFalse(journal.unresolved(scope, task))
    }

    @Test fun unknownCreateCannotBeErasedByReopeningAndSettlingOrByANewTask() = runTest {
        val tree = object : TemporaryTree(temp.root.toPath()) {
            override fun createNew(name: String): String { super.createNew(name); error("lost return") }
        }
        assertTrue(runCatching { execute(tree) }.isFailure)
        assertEquals(2, sent.size)
        assertTrue(journal.unresolved(scope, task))
        assertTrue(runCatching { execute(tree) { SETTLE_GROUPS } }.isFailure)
        assertEquals(2, sent.size)
        assertTrue(runCatching { execute(tree, "task_" + "c".repeat(32)) }.isFailure)
        assertEquals(1, tree.calls)
        assertTrue(journal.unresolved(scope, task))
    }

    @Test fun forgedSuccessCannotReplaceAnIncompleteGroupOrClearTheMarker() = runTest {
        val tree = TemporaryTree(temp.root.toPath())
        adjust = { if (it["state"] == JsonPrimitive("PARTIAL_DONE"))
            JsonObject(it + ("state" to JsonPrimitive("VERIFIED_DONE"))) else it }
        assertTrue(runCatching { execute(tree) }.isFailure)
        assertEquals(1, tree.calls)
        assertTrue(journal.unresolved(scope, task))
    }

    @Test fun lateLocalMutationInvalidatesAnOtherwiseMatchingPartial() = runTest {
        val tree = TemporaryTree(temp.root.toPath())
        adjust = {
            if (it["state"] == JsonPrimitive("PARTIAL_DONE")) check(File(tree.listChildren().single().id, "changed").mkdir())
            it
        }
        assertTrue(runCatching { execute(tree) }.isFailure)
        assertEquals(1, tree.calls)
        assertTrue(journal.unresolved(scope, task))
    }

    @Test fun backgroundDuringEditDoesNotSpendTheTicketOrAcceptSettlement() = runTest {
        val tree = TemporaryTree(temp.root.toPath())
        assertTrue(runCatching { execute(tree) { current = false; SETTLE_GROUPS } }.isFailure)
        assertEquals(1, sent.size)
        assertEquals(0, tree.calls)
        assertFalse(journal.unresolved(scope, task))
    }

    @Test fun backgroundAfterWriteLeavesItUnresolved() = runTest {
        val tree = TemporaryTree(temp.root.toPath())
        assertTrue(runCatching { execute(tree) {
            if (it.owners.isEmpty()) null else { current = false; SETTLE_GROUPS }
        } }.isFailure)
        assertEquals(3, sent.size)
        assertEquals(1, tree.calls)
        assertTrue(journal.unresolved(scope, task))
    }

    @Test fun onlyCurrentGroupWindowCanResumeAndArchivedResultsNeverReauthorize() {
        val open = PlanStatus(task, scope, 1, "PAUSED", "修改分组", goal = goal, folderWindow = newPlanId())
        assertTrue(open.currentCheckpoint(open))
        assertFalse(open.currentCheckpoint(open.copy(folderWindow = newPlanId())))
        val saved = Json.encodeToString(open)
        assertFalse(saved.contains(requireNotNull(open.folderWindow)))
        assertFalse(Json.decodeFromString<PlanStatus>(saved).canResume)
        val stopped = open.copy(state = "CANCELLED", goal = goal + DISPLAY_AMENDMENT + "取消第2组",
            folderWindow = null, turnBoundaries = listOf(PlanTurnBoundary(goal.length, 1)))
        val restored = Json.decodeFromString<PlanStatus>(Json.encodeToString(stopped))
        assertEquals(listOf(goal, "取消第2组"), restored.canvasTurns().map { it.wish })
        assertFalse(restored.canResume)
        assertFalse(restored.mayRunAgain())
        assertTrue(stopped.copy(goal = "查一下存储").mayRunAgain())
    }

    @Test fun onlyVerifiedAndLocallySettledCanSignalSuccess() {
        val status = PlanStatus(task, scope, 1, "VERIFIED_DONE", "结果", goal = goal)
        for ((state, label) in mapOf("VERIFIED_DONE" to "已完成", "PARTIAL_DONE" to "部分完成",
            "FALSE_DONE" to "未达标", "UNKNOWN" to "结果待核实", "CANCELLED" to "已停止")) {
            val known = status.copy(state = state)
            assertEquals(label, known.outcomeLabel)
            assertEquals(state == "VERIFIED_DONE", known.verifiedOutcome)
            assertTrue(known.liveProgressUiState(true).isTerminal)
            assertFalse(known.liveProgressUiState(true).expanded)
            assertFalse(known.mayRunAgain())
            val unknown = known.copy(unresolved = true)
            assertFalse(unknown.verifiedOutcome)
            assertEquals("结果待核实", unknown.outcomeLabel)
        }
    }
}
