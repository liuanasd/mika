package com.wangzan101.mika.core.cap.computesandbox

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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.util.Base64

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
            "timeoutSec" to int("Optional timeout in seconds (1-600; defaults to user setting).", 1, 600),
        ),
        required = listOf("command"),
    )

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val cap = ctx.computeSandboxCap ?: return unavailable()
        val provider = cap.provider ?: return unavailable()
        val command = a.str("command", 1, 20_000) ?: return unavailable()
        val timeout = a.int("timeoutSec", 1, 600) ?: cap.defaultTimeoutSec()
        val sid = cap.safeSessionId()
        val r = provider.exec(
            sessionId = sid,
            command = command,
            timeoutSec = timeout,
            allowNetwork = cap.allowNetwork(),
        )
        return buildExecExecution(provider, sid, r)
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
            "append" to buildJsonObject {
                put("type", "boolean")
                put("description", "Append to the existing file instead of overwriting if true (default false).")
            },
        ),
        required = listOf("path", "content"),
    )

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val cap = ctx.computeSandboxCap ?: return unavailable()
        val provider = cap.provider ?: return unavailable()
        val path = a.str("path") ?: return unavailable()
        val content = a.str("content", min = 0) ?: ""
        val append = a.bool("append", false)
        val sid = cap.safeSessionId()
        val finalContent = if (append) {
            val prev = provider.readFile(sid, path, 2 * 1024 * 1024)
            if (prev.ok) prev.content + content else content
        } else {
            content
        }
        val r = provider.writeFile(sid, path, finalContent)
        return ToolExecution(
            buildJsonObject {
                put("ok", r.ok)
                put("path", r.path)
                put("size", r.size)
                if (append) put("appended", true)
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
            "offsetLine" to int("Optional 1-based start line for paginated file reading.", 1, 500_000),
            "limitLines" to int("Optional max lines to return when offsetLine is set (1-2000).", 1, 2000),
        ),
        required = listOf("path"),
    )

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val cap = ctx.computeSandboxCap ?: return unavailable()
        val provider = cap.provider ?: return unavailable()
        val path = a.str("path") ?: return unavailable()
        val maxBytes = a.int("maxBytes", 1024, 1_048_576) ?: 256 * 1024
        val offsetLine = a.int("offsetLine", 1, 500_000)
        val limitLines = a.int("limitLines", 1, 2000)
        val r = provider.readFile(cap.safeSessionId(), path, maxBytes)
        if (!r.ok || (offsetLine == null && limitLines == null)) {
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
        val lines = r.content.split('\n')
        val startIdx = ((offsetLine ?: 1) - 1).coerceIn(0, lines.size)
        val count = (limitLines ?: 400).coerceAtLeast(1)
        val endIdx = (startIdx + count).coerceAtMost(lines.size)
        val sliced = lines.subList(startIdx, endIdx).joinToString("\n")
        return ToolExecution(
            buildJsonObject {
                put("ok", true)
                put("path", r.path)
                put("content", sliced)
                put("size", r.size)
                put("total_lines", lines.size)
                put("offset_line", startIdx + 1)
                put("returned_lines", endIdx - startIdx)
                put("truncated", r.truncated || endIdx < lines.size)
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
        val local = cap.localSandbox?.takeIf { it.supportsWorkspaceTransfer() }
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

        val wr = provider.writeFileBytes(cap.safeSessionId(), remoteRel, bytes)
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
        val local = cap.localSandbox?.takeIf { it.supportsWorkspaceTransfer() }
            ?: return failJson("phone_workspace_unavailable", "Phone local workspace is unavailable.")

        val rawRemote = a.str("remotePath", max = 1024) ?: return failJson("invalid_path", "remotePath is required")
        val remoteRel = normalizeRemoteRel(rawRemote)
            ?: return failJson("invalid_path", "remotePath escapes /workspace.")
        val rawPhone = a.str("phonePath", max = 4096) ?: "${SandboxPaths.WORKSPACE}/$remoteRel"
        val normPhone = normalizePhoneWorkspaceFile(rawPhone)
            ?: return failJson("path_outside_workspace", "phonePath must be a writable path under /workspace/.")
        val overwrite = a.bool("overwrite", true)

        val rd = provider.readFileBytes(cap.safeSessionId(), remoteRel, MAX_TRANSFER_BYTES)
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

internal object SandboxRunPythonTool : ComputeSandboxTool {
    override val verb = Verb.SandboxRunPython
    override val label = "沙盒运行 Python"
    override val risk = Risk.Write
    override val logged = true
    override val wideTarget = true
    private val ARTIFACT_EXTS = setOf("png", "jpg", "jpeg", "svg", "pdf", "xlsx", "csv", "docx", "pptx", "html", "zip")

    override val def = ToolDef(
        name = "sandbox_run_python",
        description = Prompts.tool("sandbox_run_python"),
        props = mapOf(
            "code" to buildJsonObject {
                put("type", "string")
                put("description", "Python 3.11 code to execute directly inside /workspace, 1-30000 chars.")
                put("minLength", 1)
                put("maxLength", 30000)
            },
            "timeoutSec" to int("Optional timeout in seconds (1-600; defaults to user setting).", 1, 600),
            "autoPullArtifacts" to buildJsonObject {
                put("type", "boolean")
                put("description", "Automatically pull newly generated charts/documents (.png/.pdf/.xlsx/...) back to phone /workspace (default true).")
            },
        ),
        required = listOf("code"),
    )

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val cap = ctx.computeSandboxCap ?: return unavailable()
        val provider = cap.provider ?: return unavailable()
        val code = a.str("code", 1, 30_000) ?: return unavailable()
        val timeout = a.int("timeoutSec", 1, 600) ?: cap.defaultTimeoutSec()
        val autoPull = a.bool("autoPullArtifacts", true)
        val sid = cap.safeSessionId()
        val ts = System.currentTimeMillis()
        val scriptRel = ".mika/py_$ts.py"
        val wr = provider.writeFile(sid, scriptRel, code)
        if (!wr.ok) {
            return failJson("write_failed", wr.error ?: "Failed to write Python script.")
        }
        val marker = "__AURA_ARTIFACT_${ts}__"
        val cmd = buildString {
            append("_m=\"/tmp/.aura_m_$ts\"; touch \"\$_m\"; ")
            append("MPLBACKEND=Agg python3 -u /workspace/$scriptRel; _rc=\$?; ")
            append("find /workspace -maxdepth 3 -type f -newer \"\$_m\" ! -path '/workspace/.pylib/*' ! -path '/workspace/.mika/*' 2>/dev/null ")
            append("| head -n 12 | sed \"s|^|$marker|\"; ")
            append("rm -f \"\$_m\"; exit \$_rc")
        }
        val rawResult = provider.exec(
            sessionId = sid,
            command = cmd,
            timeoutSec = timeout,
            allowNetwork = cap.allowNetwork(),
        )
        val detectedRemote = mutableListOf<String>()
        val filteredLines = ArrayList<String>()
        for (line in rawResult.stdout.lines()) {
            if (line.startsWith(marker)) {
                val remotePath = line.removePrefix(marker).trim()
                val rel = normalizeRemoteRel(remotePath)
                val ext = rel?.substringAfterLast('.', "")?.lowercase().orEmpty()
                if (rel != null && ext in ARTIFACT_EXTS && rel !in detectedRemote) {
                    detectedRemote += rel
                }
            } else {
                filteredLines += line
            }
        }
        val cleanedResult = rawResult.copy(stdout = filteredLines.joinToString("\n").trimEnd('\n'))
        val pulledPhonePaths = mutableListOf<String>()
        val local = if (autoPull && cleanedResult.ok) cap.localSandbox?.takeIf { it.supportsWorkspaceTransfer() } else null
        if (local != null && detectedRemote.isNotEmpty()) {
            val ws = cap.localWorkspace()
            for (rel in detectedRemote.take(4)) {
                val rd = runCatching { provider.readFileBytes(sid, rel, MAX_TRANSFER_BYTES) }.getOrNull() ?: continue
                if (!rd.ok || rd.truncated || rd.bytes.isEmpty()) continue
                if (local.freeBytes() - rd.bytes.size < MIN_PHONE_FREE || local.workspaceBytes(ws) + rd.bytes.size > MAX_PHONE_WORKSPACE) break
                val targetPhone = "${SandboxPaths.WORKSPACE}/$rel"
                val normPhone = normalizePhoneWorkspaceFile(targetPhone) ?: continue
                val saved = runCatching {
                    local.tree.shared {
                        withContext(Dispatchers.IO) {
                            val (root, lrel) = local.hostRoot(ws, normPhone, forWrite = true) ?: return@withContext false
                            local.files.replace(root, lrel, rd.bytes)
                            true
                        }
                    }
                }.getOrDefault(false)
                if (saved) pulledPhonePaths += normPhone
            }
        }
        return buildExecExecution(
            provider = provider,
            sid = sid,
            r = cleanedResult,
            extraPulled = pulledPhonePaths,
            extraFollowUps = if (pulledPhonePaths.isNotEmpty()) listOf(Verb.ShareFile) else emptyList(),
        )
    }

    override fun logTarget(o: JsonObject, r: ToolExecution, ctx: ToolContext) =
        o.argStr("code")?.lineSequence()?.firstOrNull()?.take(80)

    override fun observations(o: JsonObject, r: ToolExecution, log: EvidenceLog): List<Observation> {
        val out = SandboxExecTool.observations(o, r, log).toMutableList()
        val pulled = (r.content["pulled_files"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        pulled.forEach { p -> log.writtenPaths += p }
        if (pulled.isNotEmpty()) {
            out += output("sandbox_run_python 已自动拉取产物到手机工作区：${pulled.joinToString(", ")}")
        }
        return out
    }
}

internal object SandboxListFilesTool : ComputeSandboxTool {
    override val verb = Verb.SandboxListFiles
    override val label = "列出沙盒文件"
    override val risk = Risk.Read
    override val concurrency = Concurrency.ParallelSafe
    override val def = ToolDef(
        name = "sandbox_list_files",
        description = Prompts.tool("sandbox_list_files"),
        props = mapOf(
            "path" to str("Optional relative subdirectory inside /workspace (default root /workspace)."),
            "maxDepth" to int("Optional recursion depth 1-4 (default 2).", 1, 4),
        ),
        required = emptyList(),
    )

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val cap = ctx.computeSandboxCap ?: return unavailable()
        val provider = cap.provider ?: return unavailable()
        val rawSub = a.str("path", min = 0)?.trim().orEmpty()
        val subRel = if (rawSub.isEmpty() || rawSub == "." || rawSub == "/workspace") "" else normalizeRemoteRel(rawSub)
            ?: return failJson("invalid_path", "path escapes /workspace.")
        val maxDepth = a.int("maxDepth", 1, 4) ?: 2
        val b64Sub = Base64.getEncoder().encodeToString(subRel.toByteArray(Charsets.UTF_8))
        val py = "import os,base64,json; sub=base64.b64decode('$b64Sub').decode(); base=os.path.join('/workspace',sub) if sub else '/workspace'; " +
            "res=[];\n" +
            "def walk(d,depth):\n" +
            " if depth>$maxDepth or len(res)>=150: return\n" +
            " for n in sorted(os.listdir(d)):\n" +
            "  if n in ('.pylib','.mika'): continue\n" +
            "  p=os.path.join(d,n); rel=os.path.relpath(p,'/workspace'); st=os.lstat(p); isd=os.path.isdir(p)\n" +
            "  res.append({'path':rel,'size':st.st_size,'is_dir':isd})\n" +
            "  if isd and len(res)<150: walk(p,depth+1)\n" +
            "walk(base,1) if os.path.isdir(base) else None; print(json.dumps(res,ensure_ascii=False))"
        val b64Py = Base64.getEncoder().encodeToString(py.toByteArray(Charsets.UTF_8))
        val r = provider.exec(cap.safeSessionId(), "python3 -c \"import base64;exec(base64.b64decode('$b64Py').decode())\"", timeoutSec = 15)
        if (r.status == "UNKNOWN") return failJson("UNKNOWN", "List result unverified; do not retry")
        if (!r.ok) return failJson("list_failed", r.error ?: r.stderr.ifBlank { "Failed to list files." })
        val parsed = runCatching { Json.parseToJsonElement(r.stdout.trim()) as? JsonArray }.getOrNull()
        return ToolExecution(
            buildJsonObject {
                put("ok", true)
                put("path", if (subRel.isEmpty()) "/workspace" else "/workspace/$subRel")
                if (parsed != null) put("entries", parsed) else put("raw", r.stdout.take(8_000))
            },
        )
    }
}

internal object SandboxEditFileTool : ComputeSandboxTool {
    override val verb = Verb.SandboxEditFile
    override val label = "编辑沙盒文件"
    override val risk = Risk.Write
    override val logged = true
    override val def = ToolDef(
        name = "sandbox_edit_file",
        description = Prompts.tool("sandbox_edit_file"),
        props = mapOf(
            "path" to str("Relative path inside /workspace."),
            "oldText" to str("Exact substring to replace (1-20000 chars)."),
            "newText" to str("Replacement text (0-20000 chars)."),
            "replaceAll" to buildJsonObject {
                put("type", "boolean")
                put("description", "Replace all occurrences if true (default false requires unique match).")
            },
        ),
        required = listOf("path", "oldText", "newText"),
    )

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val cap = ctx.computeSandboxCap ?: return unavailable()
        val provider = cap.provider ?: return unavailable()
        val path = a.str("path") ?: return unavailable()
        val oldText = a.str("oldText", 1, 20_000) ?: return unavailable()
        val newText = a.str("newText", min = 0, max = 20_000) ?: ""
        val replaceAll = a.bool("replaceAll", false)
        val sid = cap.safeSessionId()
        val rd = provider.readFile(sid, path, 2 * 1024 * 1024)
        if (!rd.ok) return failJson("read_failed", rd.error ?: "Failed to read file for editing.")
        val content = rd.content
        var count = 0
        var idx = content.indexOf(oldText)
        while (idx >= 0) {
            count++
            idx = content.indexOf(oldText, idx + oldText.length)
        }
        if (count == 0) return failJson("match_not_found", "oldText was not found in $path.")
        if (count > 1 && !replaceAll) return failJson("ambiguous_match", "oldText appeared $count times in $path; pass replaceAll=true or a more specific snippet.")
        val updated = if (replaceAll) content.replace(oldText, newText) else content.replaceFirst(oldText, newText)
        val wr = provider.writeFile(sid, path, updated)
        return ToolExecution(
            buildJsonObject {
                put("ok", wr.ok)
                put("path", wr.path.ifBlank { path })
                put("replacements", if (replaceAll) count else 1)
                put("size", wr.size)
                wr.error?.let { put("error", it) }
            },
        )
    }

    override fun logTarget(o: JsonObject, r: ToolExecution, ctx: ToolContext) = o.argStr("path")
}

internal object SandboxSearchFilesTool : ComputeSandboxTool {
    override val verb = Verb.SandboxSearchFiles
    override val label = "搜索沙盒文件"
    override val risk = Risk.Read
    override val concurrency = Concurrency.ParallelSafe
    override val def = ToolDef(
        name = "sandbox_search_files",
        description = Prompts.tool("sandbox_search_files"),
        props = mapOf(
            "pattern" to str("Regex or literal search pattern (1-500 chars)."),
            "path" to str("Optional relative subdirectory inside /workspace."),
            "maxResults" to int("Max matching lines to return (1-100, default 40).", 1, 100),
        ),
        required = listOf("pattern"),
    )

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val cap = ctx.computeSandboxCap ?: return unavailable()
        val provider = cap.provider ?: return unavailable()
        val pattern = a.str("pattern", 1, 500) ?: return unavailable()
        val rawSub = a.str("path", min = 0)?.trim().orEmpty()
        val subRel = if (rawSub.isEmpty() || rawSub == "." || rawSub == "/workspace") "" else normalizeRemoteRel(rawSub)
            ?: return failJson("invalid_path", "path escapes /workspace.")
        val maxResults = a.int("maxResults", 1, 100) ?: 40
        val b64Pat = Base64.getEncoder().encodeToString(pattern.toByteArray(Charsets.UTF_8))
        val b64Sub = Base64.getEncoder().encodeToString(subRel.toByteArray(Charsets.UTF_8))
        val py = "import os,re,base64,json; pat=base64.b64decode('$b64Pat').decode(); sub=base64.b64decode('$b64Sub').decode(); " +
            "rx=re.compile(pat,re.IGNORECASE); base=os.path.join('/workspace',sub) if sub else '/workspace'; hits=[]\n" +
            "for r,dirs,files in os.walk(base):\n" +
            " dirs[:]=[d for d in dirs if d not in ('.pylib','.mika')]\n" +
            " for f in sorted(files):\n" +
            "  p=os.path.join(r,f)\n" +
            "  if os.path.getsize(p)>1048576: continue\n" +
            "  try:\n" +
            "   with open(p,'r',encoding='utf-8') as fh:\n" +
            "    for ln,line in enumerate(fh,1):\n" +
            "     if rx.search(line):\n" +
            "      hits.append(f'{os.path.relpath(p,\"/workspace\")}:{ln}: {line.strip()[:160]}')\n" +
            "      if len(hits)>=$maxResults: break\n" +
            "  except Exception: pass\n" +
            "  if len(hits)>=$maxResults: break\n" +
            " if len(hits)>=$maxResults: break\n" +
            "print(json.dumps(hits,ensure_ascii=False))"
        val b64Py = Base64.getEncoder().encodeToString(py.toByteArray(Charsets.UTF_8))
        val r = provider.exec(cap.safeSessionId(), "python3 -c \"import base64;exec(base64.b64decode('$b64Py').decode())\"", timeoutSec = 20)
        if (r.status == "UNKNOWN") return failJson("UNKNOWN", "Search result unverified; do not retry")
        if (!r.ok) return failJson("search_failed", r.error ?: r.stderr.ifBlank { "Search failed." })
        val arr = runCatching { Json.parseToJsonElement(r.stdout.trim()) as? JsonArray }.getOrNull() ?: buildJsonArray {}
        return ToolExecution(
            buildJsonObject {
                put("ok", true)
                put("pattern", pattern)
                put("count", arr.size)
                put("matches", arr)
            },
        )
    }
}

internal object SandboxWorkspaceInfoTool : ComputeSandboxTool {
    override val verb = Verb.SandboxWorkspaceInfo
    override val label = "查看沙盒信息"
    override val risk = Risk.Read
    override val concurrency = Concurrency.ParallelSafe
    override val def = ToolDef(
        name = "sandbox_workspace_info",
        description = Prompts.tool("sandbox_workspace_info"),
        props = emptyMap(),
        required = emptyList(),
    )

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val cap = ctx.computeSandboxCap ?: return unavailable()
        val provider = cap.provider ?: return unavailable()
        val sid = cap.safeSessionId()
        val health = provider.health()
        val summary = runCatching {
            provider.exec(sid, "df -h /workspace | tail -n 1 && ls -1A /workspace | grep -v -E '^\\.(pylib|mika)$' | head -n 30", timeoutSec = 10).stdout.trim()
        }.getOrDefault("")
        return ToolExecution(
            buildJsonObject {
                put("ok", health.ok)
                put("session_id", sid)
                put("isolation_mode", health.isolationMode)
                put("free_mem_mb", health.freeMemMb)
                put("total_mem_mb", health.totalMemMb)
                put("allow_network", cap.allowNetwork())
                put("preinstalled_tools", buildJsonArray { health.preinstalledTools.forEach { add(it) } })
                if (summary.isNotEmpty()) put("workspace_summary", summary)
                health.error?.let { put("error", it) }
            },
        )
    }
}

internal object SandboxResetSessionTool : ComputeSandboxTool {
    override val verb = Verb.SandboxResetSession
    override val label = "重置沙盒环境"
    override val risk = Risk.Write
    override val logged = true
    override val def = ToolDef(
        name = "sandbox_reset_session",
        description = Prompts.tool("sandbox_reset_session"),
        props = emptyMap(),
        required = emptyList(),
    )

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val cap = ctx.computeSandboxCap ?: return unavailable()
        val provider = cap.provider ?: return unavailable()
        val raw = cap.sessionId()
        val sid = SandboxSessionIds.sanitize(raw)
        // Only the explicit, canonical workspace may be reset. In particular
        // blank, truncated or invalid inputs never turn into "default".
        val canonical = if (Regex("p:[A-Za-z0-9_-]{1,62}").matches(raw)) raw.replace(':', '-') else raw
        if (canonical.isBlank() || canonical != sid) return failJson("invalid_session", "Explicit session ID required")
        val res = provider.reset(sid)
        return ToolExecution(
            buildJsonObject {
                put("ok", res.ok)
                put("session_id", sid)
                put("status", res.status)
                res.error?.let { put("error", it) }
            },
        )
    }
}

private suspend fun buildExecExecution(
    provider: SandboxProvider,
    sid: String,
    r: SandboxExecResult,
    extraPulled: List<String> = emptyList(),
    extraFollowUps: List<Verb> = emptyList(),
): ToolExecution {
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
            val wr = provider.writeFileBytes(sid, rel, rawCombined.toByteArray(Charsets.UTF_8))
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
            if (extraPulled.isNotEmpty()) {
                put("pulled_files", buildJsonArray { extraPulled.forEach { add(it) } })
                put("hint", "Generated artifacts were automatically pulled into phone /workspace/. Reference them via ![desc](/workspace/...) or share_file.")
            } else if (truncated) {
                put("truncated", true)
                fullOutputPath?.let { put("full_output_path", it) }
                put("hint", "Output exceeded inline limit and was clipped; use sandbox_read_file on full_output_path if needed.")
            }
            r.error?.let { put("error", it) }
        },
        followUpTools = extraFollowUps,
    )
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
        SandboxRunPythonTool,
        SandboxExecTool,
        SandboxWriteFileTool,
        SandboxEditFileTool,
        SandboxReadFileTool,
        SandboxListFilesTool,
        SandboxSearchFilesTool,
        SandboxWorkspaceInfoTool,
        SandboxResetSessionTool,
        SandboxSyncFromPhoneTool,
        SandboxPullToPhoneTool,
    )
}
