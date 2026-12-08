package com.wangzan101.mika.core.cap.computesandbox

import com.wangzan101.mika.core.cap.sandbox.SandboxPort
import com.wangzan101.mika.core.cap.sandbox.SandboxStatus
import com.wangzan101.mika.core.capability.Capability
import com.wangzan101.mika.core.capability.CapabilityKey
import com.wangzan101.mika.core.capability.CapabilityStatus
import com.wangzan101.mika.core.capability.PromptEnv
import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.tool.AgentTool
import com.wangzan101.mika.core.tool.ToolContext

/**
 * 用户自配远程计算沙盒能力（SSH 加密转发 + 容器隔离，或兼容 HTTP 云沙盒）。
 * [dynamicAvailability] 为 true：仅在设置已开启且通过健康自检时向模型暴露 `sandbox_*` 工具，
 * 并通过 [localSandbox] 打通手机本地工作区与远程容器 `/workspace` 的双向文件流转。
 */
internal class ComputeSandboxCapability(
    val provider: SandboxProvider?,
    val sessionId: () -> String,
    val defaultTimeoutSec: () -> Int = { 60 },
    val allowNetwork: () -> Boolean = { false },
    val localSandbox: SandboxPort? = null,
    val localWorkspace: () -> String = { "default" },
) : Capability {
    override val id: String = COMPUTE_SANDBOX
    override val folds: Boolean = false
    override val dynamicAvailability: Boolean = true

    fun available(): Boolean = provider?.isEnabledAndHealthy() == true

    fun safeSessionId(): String = SandboxSessionIds.sanitize(sessionId())

    fun localWorkspaceAvailable(): Boolean =
        localSandbox != null && localSandbox.status() !is SandboxStatus.Unsupported

    override fun status(): CapabilityStatus =
        if (available()) CapabilityStatus.Available else CapabilityStatus.Unavailable("compute sandbox disabled or unverified")

    override fun tools(): List<AgentTool> = ComputeSandboxGroup.tools

    override fun sections(env: PromptEnv): List<String> {
        if (!available() || ComputeSandboxGroup.tools.none { it.name in env.offered }) return emptyList()
        val netText = if (allowNetwork()) {
            "ON (outbound DNS 53 & HTTP/HTTPS 80/443 via isolated bridge; private LAN and host metadata blocked; pip install into /workspace/.pylib is available)."
        } else {
            "OFF (--network=none; all outbound requests are blocked). Use offline files and preinstalled libraries only."
        }
        val dynamicTools = provider?.preinstalledTools().orEmpty()
        val toolsText = if (dynamicTools.isNotEmpty()) {
            dynamicTools.joinToString(", ")
        } else {
            DEFAULT_PREINSTALLED_TOOLS
        }
        val body = Prompts.fill(
            Prompts.capability(COMPUTE_SANDBOX),
            mapOf("network" to netText, "tools" to toolsText),
        )
        return listOf(env.gate(body))
    }

    override fun onTaskStart(ctx: ToolContext) {
        ctx[KEY] = this
    }

    companion object {
        val KEY = CapabilityKey<ComputeSandboxCapability>(COMPUTE_SANDBOX)
        private const val DEFAULT_PREINSTALLED_TOOLS =
            "python3.11, jq, sqlite3, zip, unzip, curl, git, fonts-wqy-zenhei, requests, beautifulsoup4, openpyxl, pypdf, python-docx, pillow, matplotlib"
    }
}

internal val ToolContext.computeSandboxCap: ComputeSandboxCapability?
    get() = this[ComputeSandboxCapability.KEY]
