package com.wangzan101.mika.settings

import com.wangzan101.mika.core.device.CredentialKind
import com.wangzan101.mika.core.device.DeviceAccessStore
import com.wangzan101.mika.core.device.DeviceCredential
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

data class DeviceAccessConfig(val enabled: Boolean = false, val localEnabled: Boolean = false,
    val kind: CredentialKind? = null, val blocked: Boolean = false, val localBlocked: Boolean = false,
    val revision: String = "", val legacyDataPresent: Boolean = false)

/** No lock-screen secrets are loaded or written. Wake-only permission is session-local, off on every restart. */
@Suppress("UNUSED_PARAMETER")
class DeviceAccessSettings(dir: File, cipher: KeyCipher) : DeviceAccessStore {
    private val legacyFiles = listOf(File(dir, "device-access.bin"), File(dir, "device-access.bin.tmp"))
    private fun legacyPresent(): Boolean = legacyFiles.any {
        !Files.notExists(it.toPath(), LinkOption.NOFOLLOW_LINKS)
    }
    private val mutable = MutableStateFlow(DeviceAccessConfig(legacyDataPresent = legacyPresent()))
    val config = mutable.asStateFlow()
    override val enabled get() = config.value.enabled
    override val localEnabled get() = false
    override val credentialConfigured get() = false
    override val attemptBlocked get() = false

    @Synchronized fun setEnabled(on: Boolean) {
        mutable.value = DeviceAccessConfig(enabled = on, legacyDataPresent = legacyPresent())
    }

    fun setLocalEnabled(on: Boolean) {
        check(!on) { "Automatic unlock is unavailable" }
    }

    fun setCredential(kind: CredentialKind, value: String): Unit =
        error("Lock-screen credentials are no longer accepted")

    /** Historical API is deliberately inert; only the explicit local cleanup flow may remove old data. */
    fun clearCredential(): Unit = error("Use the explicit local legacy-data cleanup")

    /** Call only after explicit confirmation in the local settings UI. Never decrypt or copy old data. */
    @Synchronized internal fun clearLegacyCredential() {
        try {
            for (file in legacyFiles) {
                val path = file.toPath()
                check(!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) { "Legacy cleanup requires manual inspection" }
                Files.deleteIfExists(path)
            }
        } finally {
            mutable.value = DeviceAccessConfig(enabled = enabled, legacyDataPresent = legacyPresent())
        }
    }

    override fun credential(): DeviceCredential? = null
    override fun beginAttempt(credential: DeviceCredential): Boolean = false
    override fun beginLocalAttempt(): Boolean = false
    override fun completeAttempt(credential: DeviceCredential) = Unit
}
