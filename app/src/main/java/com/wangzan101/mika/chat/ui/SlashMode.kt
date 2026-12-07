package com.wangzan101.mika.chat.ui

import com.wangzan101.mika.core.run.ExecutionMode

data class SlashModeItem(
    val command: String,
    val title: String,
    val subtitle: String,
    val mode: ExecutionMode,
)

data class SlashCommandParse(
    val mode: ExecutionMode,
    val strippedText: String,
)

object SlashMode {
    private val allItems = listOf(
        SlashModeItem(
            command = "/主屏",
            title = "主屏直控",
            subtitle = "直接操控当前物理主屏幕，顶部实时指示并支持一键中止",
            mode = ExecutionMode.MainScreen,
        ),
        SlashModeItem(
            command = "/副屏",
            title = "虚拟副屏",
            subtitle = "在后台虚拟屏执行手机任务，不打断当前操作",
            mode = ExecutionMode.VirtualDisplay,
        ),
        SlashModeItem(
            command = "/沙盒",
            title = "计算沙盒",
            subtitle = "直接在远程 VPS 容器运行代码与文档处理",
            mode = ExecutionMode.ComputeSandbox,
        ),
    )

    private fun normalizeLeadingSlash(raw: String): String =
        if (raw.startsWith('／')) "/" + raw.drop(1) else raw

    fun availableItems(computeSandboxEnabled: Boolean, query: String = "/"): List<SlashModeItem> {
        val visible = allItems.filter { it.mode != ExecutionMode.ComputeSandbox || computeSandboxEnabled }
        val normalized = normalizeLeadingSlash(query.trim()).lowercase()
        if (normalized.isEmpty() || normalized == "/") return visible
        if (!normalized.startsWith("/")) return emptyList()
        val matched = visible.filter { item ->
            item.command.lowercase().startsWith(normalized) ||
                item.title.lowercase().contains(normalized.removePrefix("/")) ||
                modeAliases(item.mode).any { it.startsWith(normalized) }
        }
        return matched.ifEmpty { visible }
    }

    fun shouldShowMenu(input: String): Boolean {
        val trimmed = normalizeLeadingSlash(input.trimStart())
        return trimmed.startsWith("/") && !trimmed.contains(' ') && !trimmed.contains('\n')
    }

    fun parseLeadingCommand(input: String, computeSandboxEnabled: Boolean): SlashCommandParse? {
        val trimmed = normalizeLeadingSlash(input.trim())
        if (!trimmed.startsWith("/")) return null
        val firstSpace = trimmed.indexOfFirst { it == ' ' || it == '\n' }
        val cmd = (if (firstSpace < 0) trimmed else trimmed.substring(0, firstSpace)).lowercase()
        val rest = if (firstSpace < 0) "" else trimmed.substring(firstSpace + 1).trimStart()
        val mode = when (cmd) {
            "/主屏", "/main" -> ExecutionMode.MainScreen
            "/副屏", "/virtual", "/screen" -> ExecutionMode.VirtualDisplay
            "/沙盒", "/sandbox" -> if (computeSandboxEnabled) ExecutionMode.ComputeSandbox else return null
            else -> return null
        }
        return SlashCommandParse(mode, rest)
    }

    internal fun mayRoute(command: SlashCommandParse?, composerIdle: Boolean): Boolean =
        command == null || composerIdle

    fun badgeLabel(mode: ExecutionMode): String = when (mode) {
        ExecutionMode.MainScreen -> "主屏直控"
        ExecutionMode.VirtualDisplay -> "虚拟副屏"
        ExecutionMode.ComputeSandbox -> "计算沙盒"
    }

    fun shortCommand(mode: ExecutionMode): String = when (mode) {
        ExecutionMode.MainScreen -> "/主屏"
        ExecutionMode.VirtualDisplay -> "/副屏"
        ExecutionMode.ComputeSandbox -> "/沙盒"
    }

    fun nextMode(current: ExecutionMode, computeSandboxEnabled: Boolean): ExecutionMode {
        val order = buildList {
            add(ExecutionMode.VirtualDisplay)
            add(ExecutionMode.MainScreen)
            if (computeSandboxEnabled) add(ExecutionMode.ComputeSandbox)
        }
        val idx = order.indexOf(current)
        return order[(idx + 1) % order.size]
    }

    private fun modeAliases(mode: ExecutionMode): List<String> = when (mode) {
        ExecutionMode.MainScreen -> listOf("/main", "/主屏")
        ExecutionMode.VirtualDisplay -> listOf("/virtual", "/screen", "/副屏")
        ExecutionMode.ComputeSandbox -> listOf("/sandbox", "/沙盒")
    }
}
