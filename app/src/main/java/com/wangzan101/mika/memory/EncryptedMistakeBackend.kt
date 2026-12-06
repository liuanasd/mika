package com.wangzan101.mika.memory

import com.wangzan101.mika.core.learn.memory.MistakeLedgerPersistence
import com.wangzan101.mika.core.learn.memory.MistakeLedgerState
import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.settings.KeyCipher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 基于 `KeystoreKeyCipher` AES-GCM 加密的跨任务「AI 错题本」本地持久化实现：
 * 单文件原子写（`.tmp -> rename`），解密异常时不覆盖原密文文件。
 */
class EncryptedMistakeBackend(
    private val file: File,
    private val cipher: KeyCipher,
) : MistakeLedgerPersistence {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val _brokenNotice = MutableStateFlow<String?>(null)
    val brokenNotice: StateFlow<String?> = _brokenNotice.asStateFlow()

    @Synchronized
    override fun load(): MistakeLedgerState {
        if (!file.exists()) {
            _brokenNotice.value = null
            return MistakeLedgerState()
        }
        return try {
            val plain = cipher.decrypt(file.readBytes()).toString(Charsets.UTF_8)
            _brokenNotice.value = null
            json.decodeFromString(MistakeLedgerState.serializer(), plain)
        } catch (t: Throwable) {
            _brokenNotice.value = t.message ?: "mistakes_decrypt_failed"
            MistakeLedgerState()
        }
    }

    @Synchronized
    override fun save(state: MistakeLedgerState) {
        file.parentFile?.mkdirs()
        val encoded = json.encodeToString(MistakeLedgerState.serializer(), state).toByteArray(Charsets.UTF_8)
        AtomicFiles.write(file, cipher.encrypt(encoded), durable = false)
    }

    @Synchronized
    override fun wipe() {
        runCatching { file.delete() }
        _brokenNotice.value = null
    }
}
