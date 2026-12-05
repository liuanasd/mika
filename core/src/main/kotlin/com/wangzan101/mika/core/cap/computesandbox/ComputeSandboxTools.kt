package com.wangzan101.mika.core.cap.computesandbox

import com.wangzan101.mika.core.cap.sandbox.SandboxPort
import com.wangzan101.mika.core.cap.sandbox.SandboxStatus
import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.screen.observation.ObsKind
import com.wangzan101.mika.core.screen.observation.Observation
import com.wangzan101.mika.core.screen.observation.Place
import com.wangzan101.mika.core.tool.AgentTool
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.Concurrency
import com.wangzan101.mika.core.tool.EvidenceLog
import com.wangzan101.mika.core.tool.OutputClip
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolDef
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.argStr
import com.wangzan101.mika.core.tool.bool
import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.str
import com.wangzan101.mika.core.workspace.SandboxError
import com.wangzan101.mika.core.workspace.SandboxPaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

const val COMPUTE_SANDBOX = "compute_sandbox"
private const val MAX_TRANSFER_BYTES = 18 * 1024 * 1024
private const val MIN_PHONE_FREE = 500L * 1024 * 1024
private const val MAX_PHONE_WORKSPACE = 4L * 1024 * 1024 * 1024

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
        val (shownStdout, outClipped) = OutputClip.clip(r.stdout, head = 4000, tail = 10000)
        val (shownStderr, errClipped) = OutputClip.clip(r.stderr, head = 2000, tail = 4000)
        val truncated = outClipped || errClipped
        val fullOutputPath = if (truncated) {
            val rawCombined = buildString {
                if (r.stdout.isNotEmpty()) append(r.stdout)
                if (r.stderr.isNotEmpty()) {
                    if (isNotEmpty()) append("\n")
                    append("[stderr]\n").append(r.stderr)
                }
            }
            val rel = ".mika/out-${System.currentTimeMillis()}.log"
            runCatching {
                val wr = provider.writeFileBytes(cap.sessionId(), rel, rawCombined.toByteArray(Charsets.UTF_8))
                if (wr.ok) wr.path else null
            }.getOrNull()
        } else {
            null
        }
        return ToolExecution(
            buildJsonObject {
                put("ok", r.ok)
                if (r.taskId.isNotBlank()) put("task_id", r.taskId)
                put("status", r.status)
                put("stdout", shownStdout)
                put("stderr", shownStderr)
                put("exit_code", r.exitCode)
                put("timed_out", r.timedOut)
                put("duration_ms", r.durationMs)
                if (truncated) {
                    put("truncated", true)
                    fullOutputPath?.let { put("full_output_path", it) }
                    put("hint", "Output exceeded inline limit and was clipped; use sandbox_read_file on full_output_path if needed.")
                }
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

internal object SandboxSyncFromPhoneTool : ComputeSandboxTool {
    override val verb = Verb.SandboxSyncFromPhone
    override val label = "同步文件到沙盒"
    override val risk = Risk.Write
    override val wideTarget = true
    override fun available(ctx: ToolContext): Boolean =
        ctx.computeSandboxCap?.let { it.available() && it.localWorkspaceAvailable() } == true
    override fun offered(ctx: ToolContext): Boolean = available(ctx)

    override val def = ToolDef(
        name = "sandbox_sync_from_phone",
        description = Prompts.tool("sandbox_sync_from_phone"),
        props = mapOf(
            "phonePath" to str("Phone local workspace file path under /workspace, e.g. /workspace/inbox/report.xlsx or /workspace/shot.png."),
            "remotePath" to str("Optional destination path inside remote sandbox /workspace (defaults to the same relative path)."),
        ),
        required = listOf("phonePath"),
    )

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val cap = ctx.computeSandboxCap ?: return unavailable()
        val provider = cap.provider ?: return unavailable()
        val local = cap.localSandbox?.takeIf { it.status() !is SandboxStatus.Unsupported }
            ?: return failJson("phone_workspace_unavailable", "Phone local workspace is unavailable.")

        val rawPhone = a.str("phonePath", max = 4096) ?: return failJson("invalid_path", "phonePath is required")
        val normPhone = normalizePhoneWorkspaceFile(rawPhone)
            ?: return failJson("path_outside_workspace", "phonePath must be a file under /workspace/.")
        val remoteRel = normalizeRemoteRel(a.str("remotePath", max = 1024) ?: normPhone.removePrefix("${SandboxPaths.WORKSPACE}/"))
            ?: return failJson("invalid_path", "remotePath escapes /workspace.")

        val ws = cap.localWorkspace()
        val bytes = try {
            local.tree.shared {
                withContext(Dispatchers.IO) {
                    val (root, rel) = local.hostRoot(ws, normPhone, forWrite = false)
                        ?: throw SandboxError("path_outside_workspace", "phonePath is outside /workspace.", recoverable = true)
                    local.files.openRead(root, rel).use { g ->
                        val size = g.size
                        if (size > MAX_TRANSFER_BYTES) {
                            throw SandboxError("file_too_large", "File exceeds ${MAX_TRANSFER_BYTES shr 20} MiB transfer limit.", recoverable = true)
                        }
                        g.read(0L, size.toInt())
                    }
                }
            }
        } catch (e: SandboxError) {
            return failJson(e.code, e.message ?: e.code)
        }

        val wr = provider.writeFileBytes(cap.sessionId(), remoteRel, bytes)
        return ToolExecution(
            buildJsonObject {
                put("ok", wr.ok)
                put("phone_path", normPhone)
                put("remote_path", wr.path.ifBlank { "/workspace/$remoteRel" })
                put("size", bytes.size)
                wr.error?.let { put("error", it) }
            },
        )
    }

    override fun logTarget(o: JsonObject, r: ToolExecution, ctx: ToolContext) = o.argStr("phonePath")

    override fun observations(o: JsonObject, r: ToolExecution, log: EvidenceLog): List<Observation> {
        if (!resOk(r)) return emptyList()
        return listOf(output("sandbox_sync_from_phone 已同步 ${resStr(r, "phone_path")} -> ${resStr(r, "remote_path")} (${resStr(r, "size")} 字节)"))
    }
}

internal object SandboxPullToPhoneTool : ComputeSandboxTool {
    override val verb = Verb.SandboxPullToPhone
    override val label = "拉取沙盒文件到手机"
    override val risk = Risk.Write
    override val wideTarget = true
    override fun available(ctx: ToolContext): Boolean =
        ctx.computeSandboxCap?.let { it.available() && it.localWorkspaceAvailable() } == true
    override fun offered(ctx: ToolContext): Boolean = available(ctx)

    override val def = ToolDef(
        name = "sandbox_pull_to_phone",
        description = Prompts.tool("sandbox_pull_to_phone"),
        props = mapOf(
            "remotePath" to str("Relative path (or /workspace/...) in the remote compute sandbox, e.g. chart.png or /workspace/out/report.xlsx."),
            "phonePath" to str("Optional target path in the phone local workspace (defaults to /workspace/<remotePath>)."),
            "overwrite" to buildJsonObject {
                put("type", "boolean")
                put("description", "Overwrite existing phone workspace file if true (default true).")
            },
        ),
        required = listOf("remotePath"),
    )

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val cap = ctx.computeSandboxCap ?: return unavailable()
        val provider = cap.provider ?: return unavailable()
        val local = cap.localSandbox?.takeIf { it.status() !is SandboxStatus.Unsupported }
            ?: return failJson("phone_workspace_unavailable", "Phone local workspace is unavailable.")

        val rawRemote = a.str("remotePath", max = 1024) ?: return failJson("invalid_path", "remotePath is required")
        val remoteRel = normalizeRemoteRel(rawRemote)
            ?: return failJson("invalid_path", "remotePath escapes /workspace.")
        val rawPhone = a.str("phonePath", max = 4096) ?: "${SandboxPaths.WORKSPACE}/$remoteRel"
        val normPhone = normalizePhoneWorkspaceFile(rawPhone)
            ?: return failJson("path_outside_workspace", "phonePath must be a writable path under /workspace/.")
        val overwrite = a.bool("overwrite", true)

        val rd = provider.readFileBytes(cap.sessionId(), remoteRel, MAX_TRANSFER_BYTES)
        if (!rd.ok) {
            return failJson("remote_read_failed", rd.error ?: "Failed to read file from remote compute sandbox.")
        }
        if (rd.truncated) {
            return failJson("file_too_large", "Remote file exceeds ${MAX_TRANSFER_BYTES shr 20} MiB transfer limit.")
        }

        val ws = cap.localWorkspace()
        val bytes = rd.bytes
        if (local.freeBytes() - bytes.size < MIN_PHONE_FREE || local.workspaceBytes(ws) + bytes.size > MAX_PHONE_WORKSPACE) {
            return failJson("storage_low", "Not enough phone storage space for this file.")
        }

        try {
            local.tree.shared {
                withContext(Dispatchers.IO) {
                    val (root, rel) = local.hostRoot(ws, normPhone, forWrite = true)
                        ?: throw SandboxError("path_outside_workspace", "phonePath is outside /workspace.", recoverable = true)
                    if (overwrite) {
                        local.files.replace(root, rel, bytes)
                    } else {
                        local.files.createNew(root, rel).use { it.write(bytes) }
                    }
                }
            }
        } catch (e: SandboxError) {
            return failJson(e.code, e.message ?: e.code)
        }

        return ToolExecution(
            buildJsonObject {
                put("ok", true)
                put("remote_path", "/workspace/$remoteRel")
                put("phone_path", normPhone)
                put("size", bytes.size)
                put("hint", "Saved to phone local workspace; you can now share it with share_file or reference $normPhone in Markdown.")
            },
            followUpTools = listOf(Verb.ShareFile),
        )
    }

    override fun logTarget(o: JsonObject, r: ToolExecution, ctx: ToolContext) = resStr(r, "phone_path") ?: o.argStr("remotePath")

    override fun observations(o: JsonObject, r: ToolExecution, log: EvidenceLog): List<Observation> {
        if (!resOk(r)) return emptyList()
        val phonePath = resStr(r, "phone_path") ?: return emptyList()
        log.writtenPaths += phonePath
        return listOf(output("sandbox_pull_to_phone 已拉取 ${resStr(r, "remote_path")} -> $phonePath (${resStr(r, "size")} 字节)"))
    }
}

private fun normalizePhoneWorkspaceFile(raw: String): String? {
    val norm = SandboxPaths.normalize(raw) ?: return null
    if (!SandboxPaths.isWritable(norm) || norm == SandboxPaths.WORKSPACE) return null
    return norm
}

private fun normalizeRemoteRel(raw: String): String? {
    var rel = raw.trim().replace('\\', '/')
    if (rel == "/workspace" || rel.isEmpty()) return null
    if (rel.startsWith("/workspace/")) rel = rel.removePrefix("/workspace/")
    rel = rel.trimStart('/')
    if (rel.isEmpty() || rel == ".") return null
    val segs = rel.split('/')
    if (segs.any { it.isEmpty() || it == "." || it == ".." }) return null
    return rel
}

private fun failJson(code: String, error: String) = ToolExecution(
    buildJsonObject {
        put("ok", false)
        put("error", code)
        put("message", error)
    },
)

private fun output(text: String, place: Place? = null, authored: String? = null) =
    Observation(ObsKind.Output, text, source = COMPUTE_SANDBOX, place = place, authored = authored)

private fun unavailable() = failJson("compute_sandbox_unavailable", "Compute sandbox is unavailable or not verified.")

object ComputeSandboxGroup {
    internal val tools: List<AgentTool> = listOf(
        SandboxExecTool,
        SandboxWriteFileTool,
        SandboxReadFileTool,
        SandboxSyncFromPhoneTool,
        SandboxPullToPhoneTool,
    )
}
