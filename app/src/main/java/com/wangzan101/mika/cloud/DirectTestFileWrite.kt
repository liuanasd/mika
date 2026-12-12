package com.wangzan101.mika.cloud

import android.content.Context
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.FileAlreadyExistsException
import java.io.IOException
import java.security.MessageDigest

/**
 * A narrowly scoped first user-origin write capability. Only the dashboard's
 * direct user submission calls it; no Relay, agent tool, or follow-up grants it.
 */
internal object DirectTestFileWrite {
    private const val DevPackage = "com.wangzan101.mika.dev"
    private const val Prefix = "在 Mika 测试目录新建文件"
    private val command = Regex("^在 Mika 测试目录新建文件 ([A-Za-z0-9][A-Za-z0-9_-]{0,47}\\.txt)[，,]内容[:：]([A-Za-z0-9 _.-]{1,96})$")

    internal data class Request(val name: String, val content: String)
    internal sealed interface Result {
        data class Created(val name: String, val sha256: String) : Result
        data class PlanFailed(val code: String) : Result
        data object Exists : Result
        data object Unverified : Result
    }

    fun recognizes(context: Context, input: String): Boolean =
        context.packageName == DevPackage && input.trimStart().startsWith(Prefix)

    fun parse(input: String): Request? =
        command.matchEntire(input.trim())?.let { Request(it.groupValues[1], it.groupValues[2]) }

    // Accept the submitted text, not a separately supplied path or payload.
    @Synchronized
    fun execute(context: Context, submitted: String): Result {
        if (!recognizes(context, submitted)) return Result.Unverified
        val (name, content) = parse(submitted) ?: return Result.Unverified
        val data = content.toByteArray(UTF_8)
        val root = context.filesDir.toPath().resolve("user-authorized-test")
        val target = root.resolve(name)
        return try {
            try { Files.createDirectory(root) } catch (_: FileAlreadyExistsException) { }
            if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return Result.Unverified
            if (Files.exists(target, NOFOLLOW_LINKS)) return Result.Exists
            if (Files.newDirectoryStream(root).use { it.iterator().asSequence().take(32).count() } >= 32)
                return Result.Unverified
            Files.newOutputStream(target, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { it.write(data) }
            val readBack = Files.newInputStream(target, NOFOLLOW_LINKS).use {
                val bytes = ByteArray(data.size)
                var at = 0
                while (at < bytes.size) {
                    val n = it.read(bytes, at, bytes.size - at)
                    if (n <= 0) return Result.Unverified
                    at += n
                }
                if (it.read() != -1) return Result.Unverified
                bytes
            }
            if (!readBack.contentEquals(data)) return Result.Unverified
            Result.Created(name, MessageDigest.getInstance("SHA-256").digest(readBack)
                .joinToString("") { "%02x".format(it) })
        } catch (_: FileAlreadyExistsException) {
            Result.Exists
        } catch (_: IOException) {
            Result.Unverified
        } catch (_: SecurityException) {
            Result.Unverified
        }
    }
}
