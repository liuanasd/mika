package com.wangzan101.mika.core.cap.computesandbox

import com.wangzan101.mika.core.capability.Capability
import com.wangzan101.mika.core.capability.CapabilityKey
import com.wangzan101.mika.core.capability.CapabilityStatus
import com.wangzan101.mika.core.capability.PromptEnv
import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.tool.AgentTool
import com.wangzan101.mika.core.tool.ToolContext

/**
 * 用户自配远程计算沙盒能力（SSH 加密转发 + 容器隔离，或兼容 HTTP 云沙盒）。
 * [dynamicAvailability] 为 true：仅在设置已开启且通过健康自检时向模型暴露 `sandbox_exec` / `sandbox_write_file` / `sandbox_read_file`。
 */
internal class ComputeSandboxCapability(
    val provider: SandboxProvider?,
    val sessionId: () -> String,
    val defaultTimeoutSec: () -> Int = { 60 },
    val allowNetwork: () -> Boolean = { false },
) : Capability {
    override val id: String = COMPUTE_SANDBOX
    override val folds: Boolean = false
    override val dynamicAvailability: Boolean = true

    fun available(): Boolean = provider?.isEnabledAndHealthy() == true

    override fun status(): CapabilityStatus =
        if (available()) CapabilityStatus.Available else CapabilityStatus.Unavailable("compute sandbox disabled or unverified")

    override fun tools(): List<AgentTool> = ComputeSandboxGroup.tools

    override fun sections(env: PromptEnv): List<String> {
        if (!available() || ComputeSandboxGroup.tools.none { it.name in env.offered }) return emptyList()
        val netText = if (allowNetwork()) {
            "enabled (the user explicitly allowed outbound network from the sandbox container)."
        } else {
            "disabled (--network=none; outbound internet requests inside the container are blocked)."
        }
        val body = Prompts.capability(COMPUTE_SANDBOX).replace("{{network}}", netText)
        return listOf(env.gate(body))
    }

    override fun onTaskStart(ctx: ToolContext) {
        ctx[KEY] = this
    }

    companion object {
        val KEY = CapabilityKey<ComputeSandboxCapability>(COMPUTE_SANDBOX)
    }
}

internal val ToolContext.computeSandboxCap: ComputeSandboxCapability?
    get() = this[ComputeSandboxCapability.KEY]
