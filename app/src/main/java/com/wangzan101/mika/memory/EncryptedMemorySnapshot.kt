package com.wangzan101.mika.memory

import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.settings.KeyCipher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Keep an unreadable snapshot in place and reject writes until a successful read or an explicit wipe. */
internal class EncryptedMemorySnapshot<T>(
    private val file: File,
    private val cipher: KeyCipher,
    private val serializer: KSerializer<T>,
    private val empty: () -> T,
    private val readFailureCode: String,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val _brokenNotice = MutableStateFlow<String?>(null)
    val brokenNotice: StateFlow<String?> = _brokenNotice.asStateFlow()
    private var readAttempted = false

    @Synchronized
    fun load(): T {
        readAttempted = true
        return try {
            // Unlike !exists(), notExists() does not classify an inaccessible file as missing.
            val state = if (Files.notExists(file.toPath())) {
                empty()
            } else {
                val plain = cipher.decrypt(file.readBytes()).toString(Charsets.UTF_8)
                json.decodeFromString(serializer, plain)
            }
            _brokenNotice.value = null
            state
        } catch (_: Exception) {
            // A decoder exception can contain portions of decrypted user data.
            _brokenNotice.value = readFailureCode
            empty()
        }
    }

    @Synchronized
    fun save(state: T) {
        // A freshly constructed backend must not bypass the read guard by calling save first.
        if (!readAttempted) load()
        if (_brokenNotice.value != null) {
            throw IOException("Cannot overwrite unreadable memory; recover or explicitly clear it first.")
        }
        file.parentFile?.mkdirs()
        val encoded = json.encodeToString(serializer, state).toByteArray(Charsets.UTF_8)
        AtomicFiles.write(file, cipher.encrypt(encoded), durable = false)
    }

    @Synchronized
    fun wipe() {
        // Propagate deletion failure without clearing the guard.
        Files.deleteIfExists(file.toPath())
        _brokenNotice.value = null
        readAttempted = true
    }
}
