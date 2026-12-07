package com.wangzan101.mika.memory

import com.wangzan101.mika.core.learn.memory.MistakeLedgerPersistence
import com.wangzan101.mika.core.learn.memory.MistakeLedgerState
import com.wangzan101.mika.settings.KeyCipher
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/** AES-GCM snapshot. Read failure leaves the original ciphertext in place and makes it read-only. */
class EncryptedMistakeBackend(
    file: File,
    cipher: KeyCipher,
) : MistakeLedgerPersistence {
    private val snapshot = EncryptedMemorySnapshot(
        file, cipher, MistakeLedgerState.serializer(), { MistakeLedgerState() }, "mistakes_decrypt_failed",
    )
    val brokenNotice: StateFlow<String?> = snapshot.brokenNotice

    override fun load(): MistakeLedgerState = snapshot.load()
    override fun save(state: MistakeLedgerState) = snapshot.save(state)
    override fun wipe() = snapshot.wipe()
}
