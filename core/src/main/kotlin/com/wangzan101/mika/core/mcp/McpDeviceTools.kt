package com.wangzan101.mika.core.mcp

import com.wangzan101.mika.core.device.DeviceAccess
import com.wangzan101.mika.core.device.toJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 主屏准备是独立的确定性流程。工具不接收凭据,凭据只能在手机设置。沿用 MCP 的认证门口。 */
internal class McpDeviceTools(private val device: DeviceAccess) {
    private val schema = buildJsonObject {
        put("type", "object"); put("properties", JsonObject(emptyMap()))
        put("required", buildJsonArray {}); put("additionalProperties", false)
    }
    val tools = listOf(
        McpTaskTools.Tool(STATE, "Read phone screen and lock state. Automated unlock is disabled.", schema, true),
        McpTaskTools.Tool(WAKE, "Wake the main phone screen with the existing remote wake permission. Does not unlock it.", schema, false),
    )

    suspend fun call(name: String, args: JsonObject): JsonObject {
        if (args.isNotEmpty()) throw McpTaskTools.ToolError("Device tools accept no arguments; unlock the phone manually.")
        val r = when (name) {
            STATE -> device.state()
            WAKE -> device.wake()
            UNLOCK -> throw McpTaskTools.ToolError("Automatic device unlock is prohibited. Unlock the phone manually.")
            else -> throw McpTaskTools.ToolError("Unknown tool: $name")
        }
        return r.toJson()
    }

    companion object {
        const val STATE = "mika_device_state"
        const val WAKE = "mika_wake_device"
        const val UNLOCK = "mika_unlock_device"
    }
}
