package com.wangzan101.mika.settings

import com.wangzan101.mika.core.device.CredentialKind
import com.wangzan101.mika.core.device.DeviceCredential
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DeviceAccessSettingsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val cipher = object : KeyCipher {
        override fun encrypt(plain: ByteArray): ByteArray = error("must not use the cipher")
        override fun decrypt(data: ByteArray): ByteArray = error("must not use the cipher")
    }
    private fun settings() = DeviceAccessSettings(tmp.root, cipher)

    @Test fun oldFilesAreNotReadOrChangedAndPermissionIsSessionOnly() {
        val synthetic = byteArrayOf(1, 3, 7, 9)
        val old = tmp.root.resolve("device-access.bin").apply { writeBytes(synthetic) }
        val pending = tmp.root.resolve("device-access.bin.tmp").apply { writeBytes(synthetic) }
        val s = settings()
        assertTrue(s.config.value.legacyDataPresent)
        assertFalse(s.enabled)
        assertFalse(s.localEnabled)
        assertNull(s.credential())
        assertFalse(s.credentialConfigured)
        assertFalse(s.attemptBlocked)
        assertTrue(runCatching { s.setCredential(CredentialKind.Pin, "synthetic") }.isFailure)
        assertTrue(runCatching { s.setLocalEnabled(true) }.isFailure)
        assertTrue(runCatching { s.clearCredential() }.isFailure)
        s.setEnabled(true)
        assertTrue(s.enabled)
        assertFalse(settings().enabled)
        assertArrayEquals(synthetic, old.readBytes())
        assertArrayEquals(synthetic, pending.readBytes())
        s.setEnabled(false)
        assertFalse(s.enabled)
        DeviceCredential(CredentialKind.Pin, charArrayOf()).use {
            assertFalse(s.beginAttempt(it))
            assertFalse(s.beginLocalAttempt())
            s.completeAttempt(it)
        }
        assertFalse(s.credentialConfigured)
    }

    @Test fun explicitCleanupTouchesOnlyKnownFilesAndIsIdempotent() {
        val old = tmp.root.resolve("device-access.bin").apply { writeText("synthetic") }
        val pending = tmp.root.resolve("device-access.bin.tmp").apply { writeText("synthetic") }
        val unrelated = tmp.root.resolve("other.bin").apply { writeText("keep") }
        val s = settings()
        s.clearLegacyCredential()
        assertFalse(old.exists())
        assertFalse(pending.exists())
        assertFalse(s.config.value.legacyDataPresent)
        assertEquals("keep", unrelated.readText())
        s.clearLegacyCredential()
        assertFalse(s.config.value.legacyDataPresent)
    }

    @Test fun cleanupNeverRecursivelyDeletesUnexpectedDirectory() {
        val dir = tmp.root.resolve("device-access.bin").apply { mkdir() }
        val nested = dir.resolve("keep").apply { writeText("synthetic") }
        val s = settings()
        assertTrue(runCatching { s.clearLegacyCredential() }.isFailure)
        assertTrue(nested.exists())
        assertTrue(s.config.value.legacyDataPresent)
    }
}
