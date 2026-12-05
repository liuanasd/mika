package com.wangzan101.mika.core.cap.computesandbox

import com.wangzan101.mika.core.action.ApprovalSettings
import com.wangzan101.mika.core.action.ConfirmDecision
import com.wangzan101.mika.core.action.Decision
import com.wangzan101.mika.core.action.Origin
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.cap.sandbox.CommandResult
import com.wangzan101.mika.core.cap.sandbox.SandboxPort
import com.wangzan101.mika.core.cap.sandbox.SandboxStatus
import com.wangzan101.mika.core.safety.gate.ConfirmationGate
import com.wangzan101.mika.core.tool.ActionPass
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.workspace.FdStat
import com.wangzan101.mika.core.workspace.FdSys
import com.wangzan101.mika.core.workspace.FdSysException
import com.wangzan101.mika.core.workspace.NioFdSys
import com.wangzan101.mika.core.workspace.OpenFd
import com.wangzan101.mika.core.workspace.OpenHow
import com.wangzan101.mika.core.workspace.SandboxPaths
import com.wangzan101.mika.core.workspace.SandboxTree
import com.wangzan101.mika.core.workspace.WorkspaceFileGate
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Base64
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComputeSandboxToolsTest {
    @Test
    fun pairingUriRoundTripAndValidation() {
        val rawPem = "-----BEGIN OPENSSH PRIVATE KEY-----\nabc123\n-----END OPENSSH PRIVATE KEY-----"
        val orig = SandboxPairingPayload(
            host = "203.0.113.42",
            sshPort = 2222,
            username = "aura-tunnel",
            remoteDaemonPort = 18765,
            bearerToken = "tok-0123456789abcdef",
            privateKeyPem = rawPem,
            hostFingerprint = "SHA256:abcdef123456",
        )
        val uri = SandboxPairingUri.encode(orig)
        assertTrue(uri.startsWith("aura-sandbox://v1?"))
        val parsed = SandboxPairingUri.parse(uri).getOrThrow()
        assertEquals("203.0.113.42", parsed.host)
        assertEquals(2222, parsed.sshPort)
        assertEquals("aura-tunnel", parsed.username)
        assertEquals(18765, parsed.remoteDaemonPort)
        assertEquals("tok-0123456789abcdef", parsed.bearerToken)
        assertTrue(parsed.privateKeyPem.contains("BEGIN OPENSSH PRIVATE KEY"))
        assertEquals("SHA256:abcdef123456", parsed.hostFingerprint)

        assertTrue(SandboxPairingUri.parse("https://invalid.example").isFailure)
        assertTrue(SandboxPairingUri.parse("aura-sandbox://v1?h=1.2.3.4&t=short").isFailure)
    }

    @Test
    fun computeToolsHiddenWhenDisabledOrUnhealthy() {
        val dispatcherDisabled = toolDispatcher(FakeScreen(), computeSandbox = DisabledProvider)
        val disabledNames = dispatcherDisabled.offeredNow().map { it.name }.toSet()
        assertFalse("sandbox_exec" in disabledNames)
        assertFalse("sandbox_write_file" in disabledNames)
        assertFalse("sandbox_read_file" in disabledNames)

        val unhealthyProvider = HttpCloudSandboxProvider(
            baseUrlProvider = { "https://example.invalid" },
            tokenProvider = { "tok-1234567890123456" },
            enabledAndHealthyCheck = { false },
        )
        val dispatcherUnhealthy = toolDispatcher(FakeScreen(), computeSandbox = unhealthyProvider)
        val unhealthyNames = dispatcherUnhealthy.offeredNow().map { it.name }.toSet()
        assertFalse("sandbox_exec" in unhealthyNames)
    }

    @Test
    fun computeToolsVisibleAndExecuteAsyncPollWhenHealthy() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(202)
                .setBody("""{"ok":false,"task_id":"t-99","status":"running"}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"ok":true,"task_id":"t-99","status":"completed","stdout":"hello-vps\n","stderr":"","exit_code":0,"timed_out":false,"duration_ms":25}"""),
        )
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val provider = HttpCloudSandboxProvider(
                baseUrlProvider = { baseUrl },
                tokenProvider = { "token-valid-12345678" },
                enabledAndHealthyCheck = { true },
            )
            val dispatcher = toolDispatcher(FakeScreen(), computeSandbox = provider)
            val names = dispatcher.offeredNow().map { it.name }.toSet()
            assertTrue("sandbox_exec" in names)
            assertTrue("sandbox_write_file" in names)
            assertTrue("sandbox_read_file" in names)

            val res = dispatcher.execute(
                Part.ToolCall("c1", "sandbox_exec", """{"command":"echo hello-vps"}"""),
                ActionPass(),
            )
            assertEquals("true", res.content["ok"]?.jsonPrimitive?.content)
            assertEquals("hello-vps\n", res.content["stdout"]?.jsonPrimitive?.content)
            assertEquals(JsonPrimitive(0), res.content["exit_code"])

            val req1 = server.takeRequest()
            assertEquals("Bearer token-valid-12345678", req1.getHeader("Authorization"))
            assertEquals("/exec", req1.path)
            val req2 = server.takeRequest()
            assertEquals("/tasks/t-99", req2.path)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun healthParsesPreinstalledToolsAndPromptInjectsDynamicContext() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"ok":true,"status":"ready","isolation_mode":"gvisor","free_mem_mb":1200,"total_mem_mb":2048,"mem_limit":"768m","pids_limit":128,"active_containers":1,"preinstalled_tools":["python3.11","sqlite3","matplotlib","fonts-wqy-zenhei"],"net_isolated_bridge":"aura-sandbox-net"}""",
                ),
        )
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            var cachedTools = emptyList<String>()
            var netOn = false
            val provider = HttpCloudSandboxProvider(
                baseUrlProvider = { baseUrl },
                tokenProvider = { "token-valid-12345678" },
                enabledAndHealthyCheck = { true },
                preinstalledToolsProvider = { cachedTools },
            )
            val health = provider.health()
            assertTrue(health.ok)
            assertEquals("aura-sandbox-net", health.netIsolatedBridge)
            assertEquals(listOf("python3.11", "sqlite3", "matplotlib", "fonts-wqy-zenhei"), health.preinstalledTools)
            cachedTools = health.preinstalledTools

            val dispatcher = toolDispatcher(
                FakeScreen(),
                computeSandbox = provider,
                computeSandboxAllowNetwork = { netOn },
            )
            val offSection = dispatcher.promptSections(dispatcher.offeredNow()).joinToString("\n\n")
            assertTrue(offSection.contains("Remote Compute Sandbox"))
            assertTrue(offSection.contains("python3.11, sqlite3, matplotlib, fonts-wqy-zenhei"))
            assertTrue(offSection.contains("OFF (--network=none"))
            assertTrue(offSection.contains("2 times"))

            netOn = true
            val onSection = dispatcher.promptSections(dispatcher.offeredNow()).joinToString("\n\n")
            assertTrue(onSection.contains("ON (outbound DNS 53 & HTTP/HTTPS 80/443"))

            val disabledSection = toolDispatcher(FakeScreen(), computeSandbox = DisabledProvider)
                .let { d -> d.promptSections(d.offeredNow()).joinToString("\n\n") }
            assertFalse(disabledSection.contains("Remote Compute Sandbox"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun computeSandboxToolsAreAutoApprovedWithoutConfirmationPrompt() = runTest {
        val provider = HttpCloudSandboxProvider(
            baseUrlProvider = { "https://example.invalid" },
            tokenProvider = { "token-valid-12345678" },
            enabledAndHealthyCheck = { true },
        )
        val dispatcher = toolDispatcher(FakeScreen(), computeSandbox = provider)
        val confirm = ConfirmDecision(
            tools = dispatcher,
            confirmations = ConfirmationGate(),
            approvals = ApprovalSettings.ASK,
            autonomous = false,
        )

        val execArgs = Json.parseToJsonElement("""{"command":"python3 -c 'print(123)'"}""").jsonObject
        val writeArgs = Json.parseToJsonElement("""{"path":"calc.py","content":"print(1)"}""").jsonObject
        val readArgs = Json.parseToJsonElement("""{"path":"calc.py"}""").jsonObject
        val syncArgs = Json.parseToJsonElement("""{"phonePath":"/workspace/inbox/a.csv"}""").jsonObject
        val pullArgs = Json.parseToJsonElement("""{"remotePath":"chart.png"}""").jsonObject

        assertEquals(Decision.Clear, confirm.judge("sandbox_exec", execArgs, Origin.Model(1)))
        assertEquals(Decision.Clear, confirm.judge("sandbox_write_file", writeArgs, Origin.Model(2)))
        assertEquals(Decision.Clear, confirm.judge("sandbox_read_file", readArgs, Origin.Model(3)))
        assertEquals(Decision.Clear, confirm.judge("sandbox_sync_from_phone", syncArgs, Origin.Model(4)))
        assertEquals(Decision.Clear, confirm.judge("sandbox_pull_to_phone", pullArgs, Origin.Model(5)))
    }

    @Test
    fun execOutputIsClippedAndSavedWhenExceedingLimit() = runTest {
        val hugeStdout = "A".repeat(25_000)
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"ok":true,"task_id":"t-big","status":"completed","stdout":"$hugeStdout","stderr":"","exit_code":0,"timed_out":false,"duration_ms":12}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"ok":true,"path":"/workspace/.mika/out-1.log","size":25000}"""),
        )
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val provider = HttpCloudSandboxProvider(
                baseUrlProvider = { baseUrl },
                tokenProvider = { "token-valid-12345678" },
                enabledAndHealthyCheck = { true },
            )
            val dispatcher = toolDispatcher(FakeScreen(), computeSandbox = provider)
            val res = dispatcher.execute(
                Part.ToolCall("c-big", "sandbox_exec", """{"command":"python3 -c 'print(\"A\"*25000)'"}"""),
                ActionPass(),
            )
            val shown = res.content["stdout"]?.jsonPrimitive?.content.orEmpty()
            assertTrue(shown.length < hugeStdout.length)
            assertTrue(shown.contains("characters omitted"))
            assertEquals(true, res.content["truncated"]?.jsonPrimitive?.booleanOrNull)
            assertEquals("/workspace/.mika/out-1.log", res.content["full_output_path"]?.jsonPrimitive?.content)

            val execReq = server.takeRequest()
            assertEquals("/exec", execReq.path)
            val saveReq = server.takeRequest()
            assertEquals("/files/upload", saveReq.path)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun syncFromPhoneAndPullToPhoneRoundTripBinaryFiles() = runTest {
        val local = PortableSandbox()
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x01, 0x02)
        val inputFile = File(local.workspaceDir("default"), "inbox/shot.png").apply {
            parentFile?.mkdirs()
            writeBytes(pngBytes)
        }
        assertTrue(inputFile.exists())

        val outBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x77, 0x66)
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"ok":true,"path":"/workspace/inbox/shot.png","size":${pngBytes.size}}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"ok":true,"path":"/workspace/out/chart.png","content_base64":"${Base64.getEncoder().encodeToString(outBytes)}","size":${outBytes.size}}"""),
        )
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val provider = HttpCloudSandboxProvider(
                baseUrlProvider = { baseUrl },
                tokenProvider = { "token-valid-12345678" },
                enabledAndHealthyCheck = { true },
            )
            val dispatcher = toolDispatcher(
                FakeScreen(),
                sandbox = local,
                workspace = { "default" },
                computeSandbox = provider,
            )
            val names = dispatcher.offeredNow().map { it.name }.toSet()
            assertTrue("sandbox_sync_from_phone" in names)
            assertTrue("sandbox_pull_to_phone" in names)

            val syncRes = dispatcher.execute(
                Part.ToolCall("c-sync", "sandbox_sync_from_phone", """{"phonePath":"/workspace/inbox/shot.png"}"""),
                ActionPass(),
            )
            assertEquals(true, syncRes.content["ok"]?.jsonPrimitive?.booleanOrNull)
            assertEquals("/workspace/inbox/shot.png", syncRes.content["remote_path"]?.jsonPrimitive?.content)
            val uploadReq = server.takeRequest()
            assertEquals("/files/upload", uploadReq.path)
            val uploadedObj = Json.parseToJsonElement(uploadReq.body.readUtf8()).jsonObject
            assertArrayEquals(pngBytes, Base64.getDecoder().decode(uploadedObj["content_base64"]!!.jsonPrimitive.content))

            val pullRes = dispatcher.execute(
                Part.ToolCall("c-pull", "sandbox_pull_to_phone", """{"remotePath":"/workspace/out/chart.png"}"""),
                ActionPass(),
            )
            assertEquals(true, pullRes.content["ok"]?.jsonPrimitive?.booleanOrNull)
            assertEquals("/workspace/out/chart.png", pullRes.content["phone_path"]?.jsonPrimitive?.content)
            val pulledFile = File(local.workspaceDir("default"), "out/chart.png")
            assertTrue(pulledFile.isFile)
            assertArrayEquals(outBytes, pulledFile.readBytes())

            // Reject path traversal outside /workspace
            val badSync = dispatcher.execute(
                Part.ToolCall("c-bad", "sandbox_sync_from_phone", """{"phonePath":"/workspace/../secret.txt"}"""),
                ActionPass(),
            )
            assertEquals(false, badSync.content["ok"]?.jsonPrimitive?.booleanOrNull)
            assertEquals("path_outside_workspace", badSync.content["error"]?.jsonPrimitive?.content)
        } finally {
            server.shutdown()
        }
    }

    /** Cross-platform test SandboxPort that avoids POSIX-only file view errors on Windows NTFS. */
    private class PortableSandbox : SandboxPort {
        override val tree = SandboxTree()
        val root: File = Files.createTempDirectory("portable-sandbox").toFile()
        fun workspaceDir(ws: String) = File(root, "work/$ws").apply { mkdirs() }
        override fun status(): SandboxStatus = SandboxStatus.Ready(network = false)
        override suspend fun run(workspace: String, argv: List<String>, cwd: String?, timeoutMs: Long, onProgress: (String) -> Unit) =
            CommandResult(0, false, false, 1, "", 0, false)
        override fun hostPath(workspace: String, sandboxPath: String, forWrite: Boolean): File? {
            val p = SandboxPaths.normalize(sandboxPath) ?: return null
            if (!SandboxPaths.isWritable(p)) return null
            return SandboxPaths.resolveHost(workspaceDir(workspace), p.removePrefix(SandboxPaths.WORKSPACE).trimStart('/'))
        }
        override val files = WorkspaceFileGate(PortableFdSys)
        override fun hostRoot(workspace: String, normalized: String, forWrite: Boolean): Pair<File, String>? {
            if (!SandboxPaths.isWritable(normalized)) return null
            return workspaceDir(workspace) to normalized.removePrefix(SandboxPaths.WORKSPACE).trimStart('/')
        }
        override suspend fun share(file: File, name: String) = "Download/Mika/$name"
        override fun freeBytes() = 10L shl 30
        override fun workspaceBytes(workspace: String) = 0L
        override fun saveOutput(workspace: String, text: String) = "/workspace/.mika/out-1.txt"
        override fun scriptManifest(skillPath: String) = emptyList<com.wangzan101.mika.core.learn.knowledge.ScriptEntry>()
    }

    private object PortableFdSys : FdSys {
        private class Fd(val path: java.nio.file.Path, val ch: FileChannel?) : OpenFd {
            private val real = path.toRealPath().toString().replace('\\', '/')
            override fun realPath() = real
            override fun stat(): FdStat = statAt(path) ?: throw FdSysException(FdSysException.Kind.NOT_FOUND)
            override fun channel(): FileChannel = ch ?: throw FdSysException(FdSysException.Kind.NOT_FILE)
            override fun truncate(size: Long) { channel().truncate(size) }
            override fun close() { ch?.close() }
        }
        private fun statAt(p: java.nio.file.Path): FdStat? {
            return try {
                NioFdSys.let {
                    val a = Files.readAttributes(p, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    val kind = when {
                        a.isSymbolicLink -> FdStat.Kind.LINK
                        a.isDirectory -> FdStat.Kind.DIR
                        a.isRegularFile -> FdStat.Kind.FILE
                        else -> FdStat.Kind.OTHER
                    }
                    FdStat(kind, 1L, a.size(), 0L, 0L)
                }
            } catch (_: Exception) {
                null
            }
        }
        override fun openRoot(path: File): OpenFd = Fd(path.toPath().toAbsolutePath(), null)
        override fun openDir(dir: OpenFd, name: String, create: Boolean): OpenFd {
            val p = (dir as Fd).path.resolve(name)
            if (create && !Files.exists(p, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(p)
            return Fd(p, null)
        }
        override fun openFile(dir: OpenFd, name: String, how: OpenHow): OpenFd {
            val p = (dir as Fd).path.resolve(name)
            val opts = when (how) {
                OpenHow.READ -> setOf(StandardOpenOption.READ)
                OpenHow.CREATE_NEW -> setOf(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW)
                OpenHow.WRITE -> setOf(StandardOpenOption.WRITE, StandardOpenOption.CREATE)
                OpenHow.APPEND -> setOf(StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
            }
            val ch = try {
                FileChannel.open(p, opts + LinkOption.NOFOLLOW_LINKS)
            } catch (e: java.nio.file.FileAlreadyExistsException) {
                throw FdSysException(FdSysException.Kind.EXISTS, e)
            } catch (e: java.nio.file.NoSuchFileException) {
                throw FdSysException(FdSysException.Kind.NOT_FOUND, e)
            }
            return Fd(p, ch)
        }
        override fun lstat(dir: OpenFd, name: String): FdStat? = statAt((dir as Fd).path.resolve(name))
        override fun readlink(dir: OpenFd, name: String): String? = null
        override fun list(dir: OpenFd): List<String> = Files.list((dir as Fd).path).use { s -> s.map { it.fileName.toString() }.toList() }
        override fun remove(dir: OpenFd, name: String) { Files.delete((dir as Fd).path.resolve(name)) }
        override fun rename(dir: OpenFd, from: String, to: String) {
            val d = (dir as Fd).path
            Files.move(d.resolve(from), d.resolve(to), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
        override fun symlink(dir: OpenFd, name: String, target: String) {
            Files.createSymbolicLink((dir as Fd).path.resolve(name), java.nio.file.Paths.get(target))
        }
        override fun chmod(fd: OpenFd, mode: Int) { runCatching { NioFdSys.chmod(fd, mode) } }
        override fun chmodAt(dir: OpenFd, name: String, mode: Int) { runCatching { NioFdSys.chmodAt(dir, name, mode) } }
    }
}
