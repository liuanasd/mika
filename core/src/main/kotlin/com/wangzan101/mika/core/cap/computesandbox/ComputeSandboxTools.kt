package com.wangzan101.mika.core.cap.computesandbox

import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.screen.observation.ObsKind
import com.wangzan101.mika.core.screen.observation.Observation
import com.wangzan101.mika.core.screen.observation.Place
import com.wangzan101.mika.core.tool.AgentTool
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.Concurrency
import com.wangzan101.mika.core.tool.EvidenceLog
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolDef
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.argStr
import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.str
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

const val COMPUTE_SANDBOX = "compute_sandbox"

internal interface ComputeSandboxTool : AgentTool {
    override val capability: String get() = COMPUTE_SANDBOX
    override val offScreen: Boolean get() = true
    override fun available(ctx: ToolContext): Boolean = ctx.computeSandboxCap?.available() == true
    override fun offered(ctx: ToolContext): Boolean = ctx.computeSandboxCap?.available() == true
}

private fun resStr(r: ToolExecution, key: String): String? = (r.content[key] as? JsonPrimitive)?.contentOrNull
private fun resOk(r: ToolExecution): Boolean = r.content["ok"] == JsonPrimitive(true)

internal object SandboxExecTool : ComputeSandboxTool {
    override val verb = Verb.SandboxExec
    override val label = "沙盒执行"
    override val risk = Risk.Write
    override val logged = true
    override val wideTarget = true
    override val def = ToolDef(
        name = "sandbox_exec",
        description = Prompts.tool("sandbox_exec"),
        props = mapOf(
            "command" to buildJsonObject {
                put("type", "string")
                put("description", "Shell command to run inside the isolated sandbox container (/workspace cwd), 1-20000 chars.")
                put("minLength", 1)
                put("maxLength", 20000)
            },
            "timeoutSec" to int("Optional timeout in seconds (1-300; defaults to user setting).", 1, 300),
        ),
        required = listOf("command"),
    )

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val cap = ctx.computeSandboxCap ?: return unavailable()
        val provider = cap.provider ?: return unavailable()
        val command = a.str("command", 1, 20_000) ?: return unavailable()
        val timeout = a.int("timeoutSec", 1, 300) ?: cap.defaultTimeoutSec()
        val r = provider.exec(
            sessionId = cap.sessionId(),
            command = command,
            timeoutSec = timeout,
            allowNetwork = cap.allowNetwork(),
        )
        return ToolExecution(
            buildJsonObject {
                put("ok", r.ok)
                if (r.taskId.isNotBlank()) put("task_id", r.taskId)
                put("status", r.status)
                put("stdout", r.stdout)
                put("stderr", r.stderr)
                put("exit_code", r.exitCode)
                put("timed_out", r.timedOut)
                put("duration_ms", r.durationMs)
                r.error?.let { put("error", it) }
            },
        )
    }

    override fun logTarget(o: JsonObject, r: ToolExecution, ctx: ToolContext) = o.argStr("command")

    override fun observations(o: JsonObject, r: ToolExecution, log: EvidenceLog): List<Observation> {
        val stdout = resStr(r, "stdout").orEmpty()
        val stderr = resStr(r, "stderr").orEmpty()
        val combined = buildString {
            if (stdout.isNotBlank()) append(stdout)
            if (stderr.isNotBlank()) {
                if (isNotEmpty()) append("\n")
                append("[stderr]\n").append(stderr)
            }
        }
        if (combined.isBlank()) return emptyList()
        return listOf(
            output(
                "退出码 ${resStr(r, "exit_code")}:\n$combined",
                Place.command("sandbox_exec「${o.argStr("command")?.take(200)}」"),
                o.argStr("command"),
            ),
        )
    }
}

internal object SandboxWriteFileTool : ComputeSandboxTool {
    override val verb = Verb.SandboxWriteFile
    override val label = "写入沙盒文件"
    override val risk = Risk.Write
    override val logged = true
    override val wideTarget = true
    override val def = ToolDef(
        name = "sandbox_write_file",
        description = Prompts.tool("sandbox_write_file"),
        props = mapOf(
            "path" to str("Relative path inside /workspace, e.g. scripts/run.py."),
            "content" to str("UTF-8 text content to write."),
        ),
        required = listOf("path", "content"),
    )

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val cap = ctx.computeSandboxCap ?: return unavailable()
        val provider = cap.provider ?: return unavailable()
        val path = a.str("path") ?: return unavailable()
        val content = a.str("content", min = 0) ?: ""
        val r = provider.writeFile(cap.sessionId(), path, content)
        return ToolExecution(
            buildJsonObject {
                put("ok", r.ok)
                put("path", r.path)
                put("size", r.size)
                r.error?.let { put("error", it) }
            },
        )
    }

    override fun logTarget(o: JsonObject, r: ToolExecution, ctx: ToolContext) = o.argStr("path")

    override fun observations(o: JsonObject, r: ToolExecution, log: EvidenceLog): List<Observation> {
        if (!resOk(r)) return emptyList()
        val p = resStr(r, "path") ?: return emptyList()
        log.writtenPaths += p
        return listOf(output("sandbox_write_file 写入 $p (${resStr(r, "size")} 字节)"))
    }
}

internal object SandboxReadFileTool : ComputeSandboxTool {
    override val verb = Verb.SandboxReadFile
    override val label = "读取沙盒文件"
    override val risk = Risk.Read
    override val concurrency = Concurrency.ParallelSafe
    override val def = ToolDef(
        name = "sandbox_read_file",
        description = Prompts.tool("sandbox_read_file"),
        props = mapOf(
            "path" to str("Relative path inside /workspace."),
            "maxBytes" to int("Optional max bytes to read (1024-1048576, default 262144).", 1024, 1048576),
        ),
        required = listOf("path"),
    )

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val cap = ctx.computeSandboxCap ?: return unavailable()
        val provider = cap.provider ?: return unavailable()
        val path = a.str("path") ?: return unavailable()
        val maxBytes = a.int("maxBytes", 1024, 1_048_576) ?: 256 * 1024
        val r = provider.readFile(cap.sessionId(), path, maxBytes)
        return ToolExecution(
            buildJsonObject {
                put("ok", r.ok)
                put("path", r.path)
                put("content", r.content)
                put("size", r.size)
                put("truncated", r.truncated)
                r.error?.let { put("error", it) }
            },
        )
    }

    override fun observations(o: JsonObject, r: ToolExecution, log: EvidenceLog): List<Observation> {
        if (!resOk(r)) return emptyList()
        val p = resStr(r, "path") ?: return emptyList()
        if (p in log.writtenPaths) return emptyList()
        val c = resStr(r, "content") ?: return emptyList()
        return listOf(output(c, Place.file("sandbox_read_file $p")))
    }
}

private fun output(text: String, place: Place? = null, authored: String? = null) =
    Observation(ObsKind.Output, text, source = COMPUTE_SANDBOX, place = place, authored = authored)

private fun unavailable() = ToolExecution(
    buildJsonObject {
        put("ok", false)
        put("error", "compute_sandbox_unavailable")
    },
)

object ComputeSandboxGroup {
    internal val tools: List<AgentTool> = listOf(SandboxExecTool, SandboxWriteFileTool, SandboxReadFileTool)
}
