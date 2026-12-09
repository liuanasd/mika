package com.wangzan101.mika.workflow

import com.wangzan101.mika.core.remote.HttpRequest
import com.wangzan101.mika.core.remote.HttpResponse
import com.wangzan101.mika.settings.AesGcmKeyCipher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import javax.crypto.KeyGenerator

class WorkflowTemplateControlTest {
    @get:Rule val tmp = TemporaryFolder()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = AesGcmKeyCipher { key }
    private val file get() = File(tmp.root, "templates.bin")
    private fun store() = WorkflowStore(file, cipher)
    private fun req(method: String, path: String = "workflow", body: String = "", query: String = "") =
        HttpRequest(method, "/api/v1/control/$path", mapOf("content-type" to "application/json"),
            body.toByteArray(), InetAddress.getLoopbackAddress(), query)

    private fun payload(revision: String, title: String = "Study") =
        """{"id":"study","expected_revision":$revision,"title":"$title","steps":[{"id":"a","title":"Read","instruction":"Read materials"},{"id":"b","title":"Write","instruction":"Write notes"}]}"""

    private fun HttpResponse.json() = Json.parseToJsonElement(body.decodeToString()).jsonObject
    private fun persisted() = Json.decodeFromString<WorkflowData>(cipher.decrypt(file.readBytes()).decodeToString())

    @Test fun remoteUpdatesSnapshotWithoutChangingOrRecoveringRuns() {
        val original = store()
        val api = WorkflowTemplateControl { original }
        assertEquals(201, api.handle(req("POST", body = payload("0"))).status)
        assertFalse(original.loaded.value)
        val run = original.start("study", 1, "local only input")
        assertEquals(WorkflowPhase.Active, run.phase)
        val second = store()
        val coldApi = WorkflowTemplateControl { second }
        val before = file.readBytes()
        val list = coldApi.handle(req("GET", path = "workflows"))
        assertEquals("no-store", list.headers["Cache-Control"])
        val templates = list.json()["templates"]!!.jsonArray
        assertEquals(1, templates.size)
        assertFalse(templates.single().jsonObject.containsKey("steps"))
        assertEquals(200, coldApi.handle(req("GET", query = "id=study")).status)
        assertArrayEquals(before, file.readBytes())
        assertEquals(200, coldApi.handle(req("POST", body = payload("1", "Updated"))).status)
        assertFalse(second.loaded.value)
        val after = persisted()
        assertEquals(run, after.runs.single())
        assertEquals(2, after.templates.single().revision)
        val afterBytes = file.readBytes()
        assertEquals(409, coldApi.handle(req("POST", body = payload("1", "Updated"))).status)
        assertArrayEquals(afterBytes, file.readBytes())
    }

    @Test fun rejectsUnsupportedFieldsMethodsIDsAndRevisionAndBodyBoundsWithoutCreatingFile() {
        val api = WorkflowTemplateControl { store() }
        assertEquals(405, api.handle(req("DELETE", query = "id=study")).status)
        assertEquals(400, api.handle(req("GET", query = "id=../../study")).status)
        assertEquals(400, api.handle(req("GET", query = "id=study&id=other")).status)
        assertEquals(400, api.handle(req("POST", body = payload("-1"))).status)
        assertEquals(400, api.handle(req("POST", body = payload("2147483647"))).status)
        assertEquals(400, api.handle(req("POST", body = payload("\"0\""))).status)
        assertEquals(400, api.handle(req("POST", body = payload("0").replace("\"id\":\"a\"", "\"id\":\"b\""))).status)
        assertEquals(400, api.handle(req("POST", body = payload("0").replaceFirst("{", "{\"shell\":\"anything\","))).status)
        assertEquals(400, api.handle(req("POST", body = payload("0", "x".repeat(101)))).status)
        assertEquals(413, api.handle(req("POST", body = "x".repeat(128 * 1024 + 1))).status)
        assertFalse(file.exists())
    }
}
