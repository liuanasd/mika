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
import java.io.File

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

    /** Never interpret unreadable settings as permission to execute defaults. */
    @Synchronized internal fun pluginEnvironment(): Map<String, String>? = runCatching {
        if (file.exists()) {
            check(file.isFile && file.length() <= 128 * 1024L)
            val obj = Json.parseToJsonElement(file.readText()) as JsonObject
            obj.mapValues { (_, value) -> (value as JsonPrimitive).also { check(it.isString) }.content }
        } else emptyMap()
    }.getOrNull()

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
