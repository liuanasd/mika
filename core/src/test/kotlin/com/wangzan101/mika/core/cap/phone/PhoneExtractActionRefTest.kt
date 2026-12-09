package com.wangzan101.mika.core.cap.phone

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiTreeNode
import com.wangzan101.mika.core.screen.uistate.UiWindowTree
import com.wangzan101.mika.core.tool.FakeScreen
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhoneExtractActionRefTest {
    @Test fun textLeavesKeepTheirRefsAndShareTheClickableRowRef() = runTest {
        val bounds = listOf(0, 100, 900, 300)
        val row = UiTreeNode("Row", bounds, ref = "@e1", clickable = true, children = listOf(
            UiTreeNode("TextView", bounds, ref = "@e2", text = "Item title"),
            UiTreeNode("TextView", bounds, ref = "@e3", text = "Location"),
            UiTreeNode("Button", bounds, ref = "@e4", text = "Separate button", clickable = true),
        ))
        val disabled = UiTreeNode("Button", bounds, ref = "@e5", text = "Disabled", clickable = true, enabled = false)
        val screen = object : ScreenPort by FakeScreen() {
            override suspend fun snapshot() = ScreenSnapshot("p1", "com.example.app", emptyList(), 1080, 2400,
                windows = listOf(UiWindowTree(1, "application", 0, null, "com.example.app",
                    true, true, listOf(row, disabled))))
        }
        val result = toolDispatcher(screen).executeRead(Part.ToolCall("e", "phone_extract", """{"mode":"text"}"""))
        val items = result.content.getValue("items").jsonArray.map { it.jsonObject }
            .associateBy { it.getValue("text").jsonPrimitive.content }
        val title = items.getValue("Item title")
        val rowRef = title.getValue("actionRef").jsonPrimitive.content
        assertEquals(rowRef, items.getValue("Location").getValue("actionRef").jsonPrimitive.content)
        org.junit.Assert.assertNotEquals(title.getValue("ref").jsonPrimitive.content, rowRef)
        val button = items.getValue("Separate button")
        assertEquals(button["ref"], button["actionRef"])
        assertNull(items.getValue("Disabled")["actionRef"])
    }
}
