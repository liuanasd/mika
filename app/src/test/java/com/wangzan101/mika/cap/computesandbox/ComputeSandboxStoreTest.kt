package com.wangzan101.mika.cap.computesandbox

import com.wangzan101.mika.core.cap.computesandbox.SandboxProviderKind
import com.wangzan101.mika.settings.KeyCipher
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComputeSandboxStoreTest {
    private val xorCipher = object : KeyCipher {
        override fun encrypt(plain: ByteArray): ByteArray = plain.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
        override fun decrypt(data: ByteArray): ByteArray = data.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
    }

    @Test
    fun encryptedRoundTripAndSignatureReset() {
        val dir = Files.createTempDirectory("cs-store-test").toFile()
        try {
            val file = File(dir, "config.enc")
            val store = ComputeSandboxStore(file, xorCipher)
            assertFalse(store.isEnabledAndVerified())

            val candidate = ComputeSandboxConfig(
                providerKind = SandboxProviderKind.SSH_TUNNEL_VPS,
                host = "203.0.113.10",
                sshPort = 22,
                username = "aura-tunnel",
                remoteDaemonPort = 18765,
                bearerToken = "secret-bearer-token-123",
                privateKeyPem = "-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n-----END OPENSSH PRIVATE KEY-----",
            )
            store.markVerifiedAndEnable(candidate, isolationMode = "gvisor", freeMemMb = 1024L, discoveredFingerprint = "SHA256:fp1")
            assertTrue(store.isEnabledAndVerified())

            // On-disk file must not contain plaintext host or token
            val diskText = file.readBytes().toString(Charsets.UTF_8)
            assertFalse(diskText.contains("203.0.113.10"))
            assertFalse(diskText.contains("secret-bearer-token-123"))

            // Reload from disk succeeds and restores verified state
            val reloaded = ComputeSandboxStore(file, xorCipher)
            assertTrue(reloaded.isEnabledAndVerified())
            assertEquals("gvisor", reloaded.current.lastIsolationMode)
            assertEquals("SHA256:fp1", reloaded.current.hostFingerprint)

            // Changing connection host clears verified/enabled flags
            reloaded.save { it.copy(host = "203.0.113.99", verified = false) }
            assertFalse(reloaded.isEnabledAndVerified())

            reloaded.clear()
            assertFalse(file.exists())
            assertFalse(reloaded.isEnabledAndVerified())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun jschBcEd25519ClassesAndFingerprintHelpersWork() {
        Class.forName("com.jcraft.jsch.bc.SignatureEd25519")
        Class.forName("com.jcraft.jsch.bc.KeyPairGenEdDSA")
        Class.forName("com.jcraft.jsch.bc.XDH")

        val fp = SshTunnelManager.sha256Fingerprint("test-host-key".toByteArray())
        assertTrue(fp.startsWith("SHA256:"))
        assertEquals("SHA256:abc", SshTunnelManager.normalizeFingerprint("SHA256:abc=="))

        val cfg = ComputeSandboxConfig(host = "203.0.113.10", sshPort = 22)
        assertTrue(SshTunnelManager.translateSshError(RuntimeException("Auth fail"), cfg).contains("公钥认证"))
        assertTrue(SshTunnelManager.translateSshError(RuntimeException("Connection refused"), cfg).contains("22"))
    }
    @org.junit.Test
    fun onlyVerifiedSha256FingerprintFormatIsAccepted() {
        val pin = SshTunnelManager.sha256Fingerprint(byteArrayOf(1, 2, 3))
        org.junit.Assert.assertEquals(pin, SshTunnelManager.configuredFingerprint(pin))
        org.junit.Assert.assertNull(SshTunnelManager.configuredFingerprint(null))
        org.junit.Assert.assertNull(SshTunnelManager.configuredFingerprint("SHA256:abc"))
    }

    @org.junit.Test
    fun refusesDaemonWithoutWorkspaceHardening() {
        val oldDaemon = com.wangzan101.mika.core.cap.computesandbox.SandboxHealth(ok = true, status = "ok")
        org.junit.Assert.assertEquals(
            "workspace_upgrade_required",
            SshTunnelVpsProvider.requireHardenedWorkspace(oldDaemon).status,
        )
        org.junit.Assert.assertTrue(
            SshTunnelVpsProvider.requireHardenedWorkspace(oldDaemon.copy(workspaceFsHardened = true)).ok,
        )
    }

}
