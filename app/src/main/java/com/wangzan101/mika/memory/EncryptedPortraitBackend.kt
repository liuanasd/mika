package com.wangzan101.mika.memory

import com.wangzan101.mika.core.learn.memory.PortraitPersistence
import com.wangzan101.mika.core.learn.memory.PortraitState
import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.settings.KeyCipher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 基于 `KeystoreKeyCipher` 硬件密钥库 AES-GCM 加密的端侧用户肖像持久化存储：
 * 单文件原子写（`.tmp -> rename`），解密异常时不覆盖原文件并上抛只读提示。
 */
class EncryptedPortraitBackend(
    private val file: File,
    private val cipher: KeyCipher,
) : PortraitPersistence {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val _brokenNotice = MutableStateFlow<String?>(null)
    val brokenNotice: StateFlow<String?> = _brokenNotice.asStateFlow()

    @Synchronized
    override fun load(): PortraitState {
        if (!file.exists()) {
            _brokenNotice.value = null
            return PortraitState()
        }
        return try {
            val plain = cipher.decrypt(file.readBytes()).toString(Charsets.UTF_8)
            _brokenNotice.value = null
            json.decodeFromString(PortraitState.serializer(), plain)
        } catch (t: Throwable) {
            _brokenNotice.value = t.message ?: "portrait_decrypt_failed"
            PortraitState()
        }
    }

    @Synchronized
    override fun save(state: PortraitState) {
        file.parentFile?.mkdirs()
        val encoded = json.encodeToString(PortraitState.serializer(), state).toByteArray(Charsets.UTF_8)
        AtomicFiles.write(file, cipher.encrypt(encoded), durable = false)
    }

    @Synchronized
    override fun wipe() {
        runCatching { file.delete() }
        _brokenNotice.value = null
    }
}
