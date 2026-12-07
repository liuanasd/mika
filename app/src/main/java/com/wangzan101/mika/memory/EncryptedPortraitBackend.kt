package com.wangzan101.mika.memory

import com.wangzan101.mika.core.learn.memory.PortraitPersistence
import com.wangzan101.mika.core.learn.memory.PortraitState
import com.wangzan101.mika.settings.KeyCipher
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/** AES-GCM snapshot. Read failure leaves the original ciphertext in place and makes it read-only. */
class EncryptedPortraitBackend(
    file: File,
    cipher: KeyCipher,
) : PortraitPersistence {
    private val snapshot = EncryptedMemorySnapshot(
        file, cipher, PortraitState.serializer(), { PortraitState() }, "portrait_decrypt_failed",
    )
    val brokenNotice: StateFlow<String?> = snapshot.brokenNotice

    override fun load(): PortraitState = snapshot.load()
    override fun save(state: PortraitState) = snapshot.save(state)
    override fun wipe() = snapshot.wipe()
}
