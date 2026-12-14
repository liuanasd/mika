package com.wangzan101.mika.cloud

import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.settings.FeatureFlagsCapsuleTest.MemoryPrefs
import kotlinx.coroutines.test.runTest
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
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.Signature

// Physical temporary directories, no Android URI, user data or public network.
internal open class TemporaryTree(private val root: Path) : SelectedTree {
    override val identity = root.toString()
    var calls = 0
    override fun checkGrant() { check(Files.isDirectory(root)) }
    override fun listChildren() = Files.newDirectoryStream(root).use { entries ->
        entries.map { LocalDirectoryEntry(it.toString(), it.fileName.toString(), Files.isDirectory(it)) }
    }
    override fun createNew(name: String): String {
        calls++
        return Files.createDirectory(root.resolve(name)).toString()
    }
    override fun empty(id: String) = Files.newDirectoryStream(java.io.File(id).toPath()).use { !it.iterator().hasNext() }
}

class FolderOutcomeTest {
    @get:Rule val temp = TemporaryFolder()
    private val task = "task_" + "b".repeat(32)
    private val scope = "test"
    private val journal = PlanJournal(MemoryPrefs())
    private val count = 2
    private val cp = "cp_" + "d".repeat(32)
    private val key = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    private var current = true
    private var requests = 0
    private var issued = 0
    private val progress = mutableListOf<Int>()
    private var adjust: (JsonObject) -> JsonObject = { it }

    private suspend fun execute(tree: TemporaryTree, id: String = task) {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            requests++
            assertEquals("v2", r.header("X-Mika-Plan"))
            val raw = Buffer().also { r.body!!.writeTo(it) }.readUtf8()
            assertFalse(raw.contains("Mika-") || raw.contains(tree.identity) || raw.contains("local-parent"))
            val input = Json.parseToJsonElement(raw).jsonObject
            val status = "state" in input
            val step = if (status) issued else ++issued
            val act = "act_" + step.toString().repeat(32)
            val body = buildJsonObject {
                put("task_id", id); put("step", step); put("checkpoint_id", cp); put("goal_revision_id", 1)
                if (status) {
                    assertEquals(JsonPrimitive(act), input["action_id"])
                    put("checkpoint_mode", "RECEIPT"); put("state", "RUNNING")
                } else {
                    val folder = input.getValue("folder_v1").jsonObject
                    assertEquals(step - 1, folder.getValue("objects").jsonArray.distinct().size)
                    if (step <= count) {
                        put("action_id", act); put("action_type", "saf_mkdir_v1"); put("ttl_ms", 60_000)
                        put("frame_id", input.getValue("frame_id")); put("folder_root", folder.getValue("root"))
                        put("learning_allowed", false); put("reuse_allowed", false)
                    } else {
                        put("checkpoint_mode", "TERMINAL"); put("state", "VERIFIED_DONE")
                    }
                }
            }
            Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(200).message("test")
                .body(adjust(body).toString().toResponseBody("application/json".toMediaType())).build()
        }.build()
        val runner = FolderOutcome(tree, journal, CloudApi("local", 89, { "unit" }, http = http),
            { bytes -> Signature.getInstance("SHA256withECDSA").run { initSign(key.private); update(bytes); sign() } },
            { current }, { 1_000L })
        runner.execute(id, scope, "在我选择的目录里创建两个空文件夹",
            "com.wangzan101.mika.dev", "89") { progress += it }
    }

    @Test fun ownerGoalOnly() {
        assertEquals(2, folderCount("请在我选的目录中新建 2 个空文件夹"))
        listOf("不要在我选的目录中新建2个空文件夹", "在我选的目录中新建0个空文件夹",
            "在我选的目录中新建9个空文件夹", "在我选的目录中新建3个空文件夹并发出去",
            "改成在我选的目录中新建2个空文件夹", "查询在我选的目录中新建2个空文件夹").forEach { assertNull(folderCount(it)) }
    }

    @Test fun requiresIndependentNewDistinctEmptyChildrenAndTerminal() = runTest {
        val tree = TemporaryTree(temp.newFolder("local-parent").toPath())
        execute(tree)
        assertEquals(listOf(0, 1, 2), progress)
        assertEquals(5, requests)
        assertEquals(2, tree.calls)
        val all = tree.listChildren()
        assertEquals(2, all.map { it.id }.distinct().size)
        assertTrue(all.all { it.directory && tree.empty(it.id) })
        assertFalse(journal.unresolved(scope, task))
    }

    @Test fun noImplicitFallbackForOldRelayOrChangedRootOrRevision() = runTest {
        val tree = TemporaryTree(temp.root.toPath())
        for (key in listOf("folder_root", "goal_revision_id", "action_type", "frame_id")) {
            issued = 0
            adjust = { JsonObject(it - key) }
            assertTrue(runCatching { execute(tree) }.isFailure)
        }
        assertEquals(0, tree.calls)
        assertFalse(journal.unresolved(scope, task))
    }

    @Test fun staleOrSteeredAfterPermitMakesNoWrite() = runTest {
        val tree = TemporaryTree(temp.root.toPath())
        adjust = { if ("state" in it) current = false; it }
        assertTrue(runCatching { execute(tree) }.isFailure)
        assertEquals(2, requests)
        assertEquals(0, tree.calls)
    }

    @Test fun existingObjectCannotCountAsFresh() = runTest {
        val existing = temp.newFolder("existing")
        val tree = object : TemporaryTree(temp.root.toPath()) {
            override fun createNew(name: String) = existing.path
        }
        assertTrue(runCatching { execute(tree) }.isFailure)
        assertEquals(2, requests)
        assertEquals(1, tree.listChildren().size)
        assertTrue(journal.unresolved(scope, task))
    }

    @Test fun lostReturnAfterCreateBlocksSameOrdinalEvenUnderNewTask() = runTest {
        val tree = object : TemporaryTree(temp.root.toPath()) {
            override fun createNew(name: String): String {
                super.createNew(name)
                error("lost local receipt")
            }
        }
        assertTrue(runCatching { execute(tree) }.isFailure)
        issued = 0
        assertTrue(runCatching { execute(tree, "task_" + "c".repeat(32)) }.isFailure)
        assertEquals(1, tree.calls)
        assertEquals(1, tree.listChildren().size)
        assertTrue(journal.unresolved(scope, task))
    }

    @Test fun noFinalReceiptIfEarlierDirectoryBecameNonempty() = runTest {
        val tree = object : TemporaryTree(temp.root.toPath()) {
            private var first: String? = null
            override fun createNew(name: String): String {
                if (first != null) check(java.io.File(first, "changed").mkdir())
                return super.createNew(name).also { first = it }
            }
        }
        assertTrue(runCatching { execute(tree) }.isFailure)
        assertEquals(4, requests)
        assertEquals(listOf(0, 1), progress)
        assertTrue(journal.unresolved(scope, task))
    }

    @Test fun revokedGrantAfterFirstWriteStopsBeforeSecondPermit() = runTest {
        val tree = object : TemporaryTree(temp.root.toPath()) {
            override fun checkGrant() { check(calls == 0) }
        }
        assertTrue(runCatching { execute(tree) }.isFailure)
        assertEquals(1, tree.calls)
        assertEquals(2, requests)
        assertTrue(journal.unresolved(scope, task))
    }

    @Test fun changedFinalStateCannotReleaseJournal() = runTest {
        val tree = TemporaryTree(temp.root.toPath())
        adjust = { response ->
            if (response["state"] == JsonPrimitive("VERIFIED_DONE")) {
                check(java.io.File(tree.listChildren().first().id, "changed").mkdir())
            }
            response
        }
        assertTrue(runCatching { execute(tree) }.isFailure)
        assertEquals(2, tree.calls)
        assertTrue(journal.unresolved(scope, task))
    }

    @Test fun unstableIdDoesNotCount() = runTest {
        val tree = object : TemporaryTree(temp.root.toPath()) {
            override fun createNew(name: String) = super.createNew(name) + "-other"
        }
        assertTrue(runCatching { execute(tree) }.isFailure)
        assertEquals(2, requests)
        assertTrue(journal.unresolved(scope, task))
    }
}
