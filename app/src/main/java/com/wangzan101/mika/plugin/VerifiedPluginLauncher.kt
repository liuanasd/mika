package com.wangzan101.mika.plugin

import android.content.Context
import android.os.Build
import android.os.Process
import android.system.Os
import android.system.OsConstants
import com.wangzan101.mika.settings.EnvVarStore
import java.io.DataInputStream
import java.io.File
import java.util.zip.ZipFile

/**
 * ProcessBuilder may use only the PackageManager-installed supervisor.
 * Verify once per local run, never against the legacy jniLibs input or a
 * plugin-provided file. There is no persistent or cross-install trust cache.
 */
internal class VerifiedPluginLauncher private constructor(
    private val context: Context,
    private val identity: List<InstalledFile>,
) {
    private data class InstalledFile(val path: String, val device: Long, val inode: Long, val size: Long, val mtime: Long)

    fun currentFile(): File? = runCatching {
        if (installed(context) == identity) File(identity.first().path) else null
    }.getOrNull()

    fun scriptsReady(): Boolean = runCatching {
        currentFile() != null && EnvVarStore.get(context).scriptSettingsAvailable()
    }.getOrDefault(false)

    fun supportsOfflineSegments(): Boolean = runCatching {
        // Android does not guarantee awk. Do not substitute a downloaded
        // interpreter, a shell tool outside the supervisor, or a network call.
        EnvVarStore.get(context).scriptSettingsAvailable(offlineOnly = true) &&
            System.getenv().keys.none(::retiredTranslateSetting) &&
            SEGMENT_TOOLS.all { File("/system/bin", it).let { f -> f.isFile && f.canExecute() } }
    }.getOrDefault(false)

    companion object {
        private const val LAUNCHER = "libmikarun.so"
        private const val ABI = "arm64-v8a"
        private const val ENTRY = "lib/$ABI/$LAUNCHER"
        private val SEGMENT_TOOLS = listOf("awk", "sed", "head", "tr", "dirname", "wc")

        private fun installed(context: Context): List<InstalledFile> {
            check(Build.VERSION.SDK_INT >= 30 && Process.is64Bit() && Build.SUPPORTED_64_BIT_ABIS.firstOrNull() == ABI)
            check(Os.uname().machine in setOf("aarch64", "arm64"))
            val app = context.applicationInfo
            val dir = File(requireNotNull(app.nativeLibraryDir))
            check(dir.isAbsolute && dir.isDirectory && !dir.canWrite())
            val launcher = File(dir, LAUNCHER)
            check(launcher.canExecute() && File("/system/bin/sh").canExecute())
            val splits = app.splitSourceDirs.orEmpty()
            check(splits.size <= 16)
            val paths = listOf(launcher, File(requireNotNull(app.sourceDir))) + splits.map { File(it) }
            return paths.map { file ->
                check(file.isAbsolute && file.canonicalFile == file && file.canRead() && !file.canWrite())
                val stat = Os.lstat(file.path)
                check(OsConstants.S_ISREG(stat.st_mode))
                InstalledFile(file.path, stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtime)
            }
        }

        /** Call off the main thread. Any ambiguous, partial or stale install is unsupported. */
        fun resolve(context: Context): VerifiedPluginLauncher? = runCatching {
            val app = context.applicationContext
            val identity = installed(app)
            val launcher = identity.first()
            check(launcher.size in 64L..4_194_304L)
            val bytes = ByteArray(launcher.size.toInt())
            DataInputStream(File(launcher.path).inputStream()).use {
                it.readFully(bytes)
                check(it.read() == -1)
            }
            check(bytes.take(6) == listOf<Byte>(127, 69, 76, 70, 2, 1) &&
                bytes[16] == 3.toByte() && bytes[17] == 0.toByte() &&
                (bytes[18].toInt() and 255) == 183 && bytes[19] == 0.toByte())
            val image = bytes.toString(Charsets.ISO_8859_1)
            check("--require-owned-lifetime" in image && "--plugin-reap-v1" in image)
            var entriesLeft = 65_536
            var matched = false
            for (apk in identity.drop(1)) {
                ZipFile(apk.path).use { zip ->
                    check(zip.size() in 1..entriesLeft)
                    entriesLeft -= zip.size()
                    for (entry in zip.entries()) {
                        if (!entry.name.substringAfterLast('/').equals(LAUNCHER, ignoreCase = true)) continue
                        check(!matched && entry.name == ENTRY && entry.size == launcher.size)
                        zip.getInputStream(entry).use { stream ->
                            val buf = ByteArray(8192)
                            var at = 0
                            while (at < bytes.size) {
                                val n = stream.read(buf, 0, minOf(buf.size, bytes.size - at))
                                check(n > 0)
                                for (i in 0 until n) check(buf[i] == bytes[at++])
                            }
                            check(stream.read() == -1)
                        }
                        matched = true
                    }
                }
            }
            check(matched && installed(app) == identity)
            VerifiedPluginLauncher(app, identity)
        }.getOrNull()
    }
}

internal const val TRANSLATE_PLUGIN = "mika.translate"
internal const val OFFLINE_TRANSLATE_VERSION = "1.2.0"

internal fun retiredTranslateSetting(name: String): Boolean =
    when (name.trim().uppercase()) {
        "MIKA_TRANSLATE_BASE", "MIKA_TRANSLATE_KEY", "MIKA_TRANSLATE_MODEL" -> true
        else -> false
    }
