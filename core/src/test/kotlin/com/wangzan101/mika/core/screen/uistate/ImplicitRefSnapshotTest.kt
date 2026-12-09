package com.wangzan101.mika.core.screen.uistate

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.tool.execute
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImplicitRefSnapshotTest {
    private val pkg = "com.example.catalog"
    private val search = UiElement(
        ref = "@e9", role = "EditText", name = "Search", centerX = 240, centerY = 130,
        bounds = listOf(80, 50, 800, 120), resourceId = "$pkg:id/search_entry",
        clickable = true, editable = true, scrollable = false,
    )
    private val page = ScreenSnapshot(
        snapshotId = "port-view", packageName = pkg, elements = listOf(search), width = 720, height = 1600,
        windows = listOf(UiWindowTree(7, "application", 0, "Catalog", pkg, active = true, focused = true,
            nodes = listOf(UiTreeNode(search.role, search.bounds, search.ref, text = search.name,
                resourceId = search.resourceId, clickable = true, editable = true)))),
    )

    private class Port(private val initial: ScreenSnapshot, val delegated: FakeScreen = FakeScreen()) : ScreenPort by delegated {
        var visible = initial
        override suspend fun snapshot() = initial
        override suspend fun peek() = visible
    }

    private fun call(name: String, args: String = "{}") = Part.ToolCall("call", name, args)

    @Test fun tapUsesLatestProvenRefAtTheActualToolEntryPoint() = runTest {
        val port = Port(page)
        // A non-registering peek may generate new port refs for the same visible tree.
        port.visible = page.copy(snapshotId = "peek-view", elements = listOf(search.copy(ref = "@e77")),
            windows = page.windows.map { it.copy(nodes = it.nodes.map { n -> n.copy(ref = "@e77") }) })
        val d = toolDispatcher(port, stableRefs = true)
        d.execute(call("phone_query", """{"resourceId":"search_entry"}"""))
        val r = d.execute(call("phone_tap", """{"ref":"@e1"}"""))
        assertEquals("true", r.content["ok"]?.jsonPrimitive?.content)
        assertEquals(listOf("tapRef @e9 port-view"), port.delegated.calls)
    }

    @Test fun typeUsesLatestProvenRefWithoutFallingBackToFocusOrCoordinates() = runTest {
        val port = Port(page)
        val d = toolDispatcher(port, stableRefs = true)
        d.execute(call("phone_query", """{"role":"EditText"}"""))
        val r = d.execute(call("phone_type_text", """{"ref":"@e1","text":"sample"}"""))
        assertEquals("true", r.content["ok"]?.jsonPrimitive?.content)
        assertEquals(listOf("type @e9 port-view sample"), port.delegated.calls)
    }

    @Test fun sameAppDifferentPageOrWindowCannotReceiveImplicitTap() = runTest {
        for (now in listOf(
            page.copy(elements = listOf(search.copy(name = "Send"))),
            page.copy(windows = page.windows.map { it.copy(id = 8) }),
            page.copy(windows = page.windows.map { it.copy(nodes = it.nodes.map { n -> n.copy(text = "Send") }) }),
            page.copy(changedDuringRead = true),
            page.copy(protected = true),
        )) {
            val port = Port(page)
            val d = toolDispatcher(port, stableRefs = true)
            d.execute(call("phone_query"))
            port.visible = now
            val r = d.execute(call("phone_tap", """{"ref":"@e1"}"""))
            assertEquals("invalid_arguments", r.content["error"]?.jsonPrimitive?.content)
            assertTrue(r.content["message"]!!.jsonPrimitive.content.contains("phone_query"))
            assertTrue(port.delegated.calls.isEmpty())
        }
    }

    @Test fun phoneTapToleratesPaddedRefBlankSnapshotAndStringClickCount() = runTest {
        val port = Port(page)
        val d = toolDispatcher(port, stableRefs = true)
        d.execute(call("phone_query", """{"resourceId":"search_entry"}"""))
        val result = d.execute(call("phone_tap", """{"ref":" @e1 ","snapshotId":" ","clicks":"1"}"""))
        assertEquals("true", result.content["ok"]?.jsonPrimitive?.content)
        assertEquals(listOf("tapRef @e9 port-view"), port.delegated.calls)
    }

    @Test fun invalidTapReportsReasonAndKeysButNeverClicksOrEchoesValues() = runTest {
        val port = Port(page)
        val d = toolDispatcher(port, stableRefs = true)
        d.execute(call("phone_query"))
        val conflicting = d.execute(call("phone_tap", """{"ref":"@e1","x":"100","y":200}"""))
        assertEquals("invalid_arguments", conflicting.content["error"]?.jsonPrimitive?.content)
        assertEquals("ref", conflicting.content["field"]?.jsonPrimitive?.content)
        assertTrue(conflicting.content["reason"]!!.jsonPrimitive.content.contains("conflicts"))
        assertEquals("""["ref","x","y"]""", conflicting.content["argumentKeys"].toString())
        val malformed = d.execute(call("phone_tap", """{"x":[],"y":100,"target":"not-telemetry-data"}"""))
        assertEquals("x", malformed.content["field"]?.jsonPrimitive?.content)
        assertEquals("""["target","x","y"]""", malformed.content["argumentKeys"].toString())
        assertTrue(!malformed.content.toString().contains("not-telemetry-data"))
        assertTrue(port.delegated.calls.isEmpty())
    }

    @Test fun missingCoordinateReportsExactFieldAndOriginalKeys() = runTest {
        val port = Port(page)
        val d = toolDispatcher(port, stableRefs = true)
        val result = d.execute(call("phone_tap", """{"x":"123","target":"private label"}"""))
        assertEquals("invalid_arguments", result.content["error"]?.jsonPrimitive?.content)
        assertEquals("y", result.content["field"]?.jsonPrimitive?.content)
        assertEquals("""["target","x"]""", result.content["argumentKeys"].toString())
        assertTrue(result.content["reason"]!!.jsonPrimitive.content.contains("required with x"))
        assertTrue(!result.content.toString().contains("private label"))
        assertTrue(port.delegated.calls.isEmpty())
    }

    @Test fun unobservedOrNonStructuralRefsAreNotReused() = runTest {
        val port = Port(page)
        val d = toolDispatcher(port, stableRefs = true)
        for (ref in listOf("@e1", "@v1")) {
            val r = d.execute(call("phone_type_text", """{"ref":"$ref","text":"sample"}"""))
            assertEquals("invalid_arguments", r.content["error"]?.jsonPrimitive?.content)
        }
        assertTrue(port.delegated.calls.isEmpty())
    }
}
