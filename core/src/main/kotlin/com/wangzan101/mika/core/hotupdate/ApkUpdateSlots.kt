package com.wangzan101.mika.core.hotupdate

import com.wangzan101.mika.core.workspace.AtomicFiles
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * Layer B: cache the exact package passed to PackageInstaller. Never load it into this process.
 * The ID is the official digest, not a URL, an installer intent, or a user preference.
 * A rollback changes the last-good cached artifact only; Android cannot silently downgrade an APK.
 */
class ApkUpdateSlots(root: File, clock: () -> Long = System::currentTimeMillis) {
    private val slots = FileSlotStore(root, clock, onRollback = { _, _ -> })

    fun state() = slots.state()

    /**
     * DownloadManager requires external storage. Import its completed transfer (or the in-app
     * downloader's) into a NEW private generation. Verify that copy, not the mutable source.
     * [verifyArchive] must enforce the package name, upgrade policy and current signer lineage.
     */
    fun stage(
        source: File,
        size: Long,
        sha256: String,
        verifyArchive: (File) -> Long,
    ): File = slots.locked { s ->
        require(size > 0 && SHA256.matches(sha256))
        val digest = sha256.lowercase()
        if (s.pendingReleaseId == digest) {
            val pending = slots.pending(s)
            val apk = File(pending, APK)
            if (apk.length() == size && matches(apk, digest) && verifyArchive(apk) == version(pending)) {
                return@locked apk
            }
        }
        val staged = slots.stage(digest) { dir ->
            val apk = File(dir, APK)
            require(source.isFile && source.length() == size)
            source.inputStream().use { input ->
                apk.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var remaining = size
                    while (remaining > 0) {
                        val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                        require(count > 0) { "Incomplete APK transfer" }
                        out.write(buffer, 0, count)
                        remaining -= count
                    }
                    require(input.read() == -1) { "Overlong APK transfer" }
                    out.fd.sync()
                }
            }
            require(matches(apk, digest)) { "APK digest mismatch" }
            val code = verifyArchive(apk)
            require(code > 0)
            check(AtomicFiles.write(File(dir, VERSION), code.toString(), durable = true))
        }
        File(slots.pending(staged), APK)
    }

    /**
     * Called once from Application.onCreate, never from installIntent(). The old process can restart
     * without installation (cancel/permission dialog): retain the pending candidate but don't serve it.
     */
    fun checkStartupHealth(
        installedCode: Long,
        verifyInstalled: (apk: File, sha256: String) -> Boolean,
    ): HotUpdateState = slots.locked { s ->
        val check = installedCheck(installedCode, verifyInstalled)
        if (s.phase != SlotPhase.PENDING_CONFIRM) {
            // A rolled-back cache can refer to an older APK. Never treat it as an OS downgrade.
            val cachedCode = version(slots.active(s))
            return@locked slots.startup(check, requireCleanTrial = true,
                checkStable = cachedCode == null || cachedCode == installedCode)
        }
        val candidate = version(slots.pending(s))
        if (candidate != null && installedCode < candidate) return@locked s
        slots.activate(check)
    }

    fun finishStartup(
        installedCode: Long,
        verifyInstalled: (apk: File, sha256: String) -> Boolean,
    ) = slots.outcome(true, installedCheck(installedCode, verifyInstalled))

    private fun installedCheck(code: Long, verify: (File, String) -> Boolean): (File, String) -> Boolean =
        { dir, digest ->
            val apk = File(dir, APK)
            version(dir) == code && matches(apk, digest) && verify(apk, digest)
        }

    private fun version(dir: File): Long? {
        val file = File(dir, VERSION)
        if (!file.isFile || Files.isSymbolicLink(file.toPath()) || file.length() !in 1..19) return null
        return file.readText().toLongOrNull()?.takeIf { it > 0 }
    }

    private fun matches(apk: File, digest: String): Boolean {
        if (!apk.isFile || Files.isSymbolicLink(apk.toPath())) return false
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        apk.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                hash.update(buffer, 0, read)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it) } == digest
    }

    private companion object {
        const val APK = "update.apk"
        const val VERSION = "version.code"
        val SHA256 = Regex("[a-fA-F0-9]{64}")
    }
}
