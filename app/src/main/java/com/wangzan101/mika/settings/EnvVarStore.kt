package com.wangzan101.mika.settings

import android.content.Context
import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.plugin.retiredTranslateSetting
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * 仅保存非敏感的插件设置。旧翻译端点配置只允许删除，禁止再写或传给脚本。
 */
class EnvVarStore(private val dir: File) {
    private val file = File(dir, FILE)
    @Volatile private var cached: Map<String, String>? = null
    private val _changes = MutableStateFlow(emptyMap<String, String>())

    /** 给设置页观察的当前值;每次改动后更新。 */
    val changes: StateFlow<Map<String, String>> get() = _changes.asStateFlow()

    @Synchronized fun all(): Map<String, String> {
        cached?.let { return it }
        val m = runCatching { read() }.getOrDefault(emptyMap())
        cached = m
        _changes.value = m
        return m
    }

    /** Admission sees a boolean, never the environment or the settings UI fallback. */
    @Synchronized internal fun scriptSettingsAvailable(offlineOnly: Boolean = false): Boolean = runCatching {
        val settings = readScriptSettings()
        !offlineOnly || settings.keys.none(::retiredTranslateSetting)
    }.getOrDefault(false)

    /** Re-open at invocation. Only a genuinely absent file means "no settings". */
    @Synchronized internal fun pluginEnvironment(): Map<String, String>? = runCatching {
        readScriptSettings().mapValues { (_, value) -> (value as JsonPrimitive).content }
    }.getOrNull()

    private fun readScriptSettings(): JsonObject {
        val path = file.toPath()
        val attributes = try {
            check(Files.readAttributes(dir.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).isDirectory)
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return JsonObject(emptyMap())
        }
        check(attributes.isRegularFile && attributes.size() in 1L..(128 * 1024L))
        val bytes = ByteArray(attributes.size().toInt())
        try {
            DataInputStream(Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)).use {
                it.readFully(bytes)
                check(it.read() == -1)
            }
            val settings = Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as JsonObject
            check(settings.all { (key, value) ->
                key.isNotBlank() && '=' !in key && '\u0000' !in key &&
                    value is JsonPrimitive && value.isString && '\u0000' !in value.content
            })
            return settings
        } finally {
            bytes.fill(0)
        }
    }

    /** 存下 [k]=[v];[v] 为空等于删掉这一条。 */
    fun set(k: String, v: String) {
        require(v.isEmpty() || !retiredTranslateSetting(k)) { "Translation endpoints are retired" }
        synchronized(this) {
            val next = all().toMutableMap()
            if (v.isEmpty()) next.remove(k) else next[k] = v
            write(next)
        }
    }

    fun remove(k: String) {
        synchronized(this) {
            val next = all().toMutableMap()
            next.remove(k)
            write(next)
        }
    }

    fun clear() {
        synchronized(this) { write(emptyMap()) }
    }

    private fun read(): Map<String, String> {
        if (!file.isFile) return emptyMap()
        val obj = Json.parseToJsonElement(file.readText()) as? JsonObject ?: return emptyMap()
        return obj.entries.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }.toMap()
    }

    private fun write(m: Map<String, String>) {
        dir.mkdirs()
        val obj = buildJsonObject { m.forEach { (k, v) -> put(k, v) } }
        check(AtomicFiles.write(file, obj.toString(), durable = false)) { "Could not save plugin settings" }
        cached = m
        _changes.value = m
    }

    companion object {
        private const val FILE = "env-vars.json"
        private val Json = Json { ignoreUnknownKeys = true }

        @Volatile private var instance: EnvVarStore? = null

        fun get(context: Context): EnvVarStore = instance ?: synchronized(this) {
            instance ?: EnvVarStore(File(context.applicationContext.filesDir, "settings")).also { instance = it }
        }
    }
}
