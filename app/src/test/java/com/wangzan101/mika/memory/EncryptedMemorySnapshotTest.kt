package com.wangzan101.mika.memory

import com.wangzan101.mika.core.learn.memory.MistakeLedgerState
import com.wangzan101.mika.core.learn.memory.MistakeLedgerStore
import com.wangzan101.mika.core.learn.memory.PortraitState
import com.wangzan101.mika.settings.AesGcmKeyCipher
import com.wangzan101.mika.settings.KeyCipher
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import javax.crypto.KeyGenerator

class EncryptedMemorySnapshotTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun cipher() = KeyGenerator.getInstance("AES")
        .apply { init(256) }
        .generateKey()
        .let { key -> AesGcmKeyCipher { key } }

    @Test fun failedDecryptPreservesPortraitUntilWipe() {
        val file = File(tmp.root, "portrait.bin")
        val originalCipher = cipher()
        val state = PortraitState(updatedAtMs = 123)
        EncryptedPortraitBackend(file, originalCipher).save(state)
        val bytes = file.readBytes()
        val unreadable = EncryptedPortraitBackend(file, cipher())

        assertEquals(PortraitState(), unreadable.load())
        assertNotNull(unreadable.brokenNotice.value)
        assertThrows(IOException::class.java) { unreadable.save(PortraitState(updatedAtMs = 456)) }
        assertArrayEquals(bytes, file.readBytes())
        assertEquals(state, EncryptedPortraitBackend(file, originalCipher).load())

        unreadable.wipe()
        assertNull(unreadable.brokenNotice.value)
        val next = PortraitState(updatedAtMs = 789)
        unreadable.save(next)
        assertEquals(next, unreadable.load())
    }

    @Test fun invalidJsonIsNotOverwrittenEvenIfSaveIsCalledBeforeLoad() {
        val file = File(tmp.root, "mistakes.bin")
        val key = cipher()
        val bytes = key.encrypt("{not-json".toByteArray())
        file.writeBytes(bytes)
        val backend = EncryptedMistakeBackend(file, key)

        assertThrows(IOException::class.java) { backend.save(MistakeLedgerState(updatedAtMs = 123)) }
        assertNotNull(backend.brokenNotice.value)
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun explicitlyClearingUnreadableMistakeLedgerAllowsNewWrites() {
        val file = File(tmp.root, "mistakes.bin")
        file.writeBytes(byteArrayOf(1, 2, 3))
        val key = cipher()
        val backend = EncryptedMistakeBackend(file, key)
        val store = MistakeLedgerStore(backend, clock = { 123 })

        assertNotNull(backend.brokenNotice.value)
        store.clearAll()

        assertNull(backend.brokenNotice.value)
        assertEquals(MistakeLedgerState(updatedAtMs = 123), EncryptedMistakeBackend(file, key).load())
    }

    @Test fun failedWipeDoesNotClearReadOnlyGuard() {
        val file = tmp.newFolder("mistakes.bin")
        val preserved = File(file, "original")
        val bytes = byteArrayOf(1, 2, 3)
        preserved.writeBytes(bytes)
        val backend = EncryptedMistakeBackend(file, cipher())

        assertEquals(MistakeLedgerState(), backend.load())
        assertNotNull(backend.brokenNotice.value)
        assertThrows(IOException::class.java) { backend.wipe() }
        assertNotNull(backend.brokenNotice.value)
        assertThrows(IOException::class.java) { backend.save(MistakeLedgerState(updatedAtMs = 123)) }
        assertArrayEquals(bytes, preserved.readBytes())
    }

    @Test fun successfulReadCanRecoverFromTemporaryDecryptFailure() {
        val file = File(tmp.root, "portrait.bin")
        val delegate = cipher()
        var available = true
        val flaky = object : KeyCipher {
            override fun encrypt(plain: ByteArray) = delegate.encrypt(plain)
            override fun decrypt(data: ByteArray): ByteArray {
                if (!available) throw IOException("temporarily unavailable")
                return delegate.decrypt(data)
            }
        }
        val state = PortraitState(updatedAtMs = 123)
        EncryptedPortraitBackend(file, delegate).save(state)
        val backend = EncryptedPortraitBackend(file, flaky)

        available = false
        backend.load()
        assertNotNull(backend.brokenNotice.value)
        available = true
        assertEquals(state, backend.load())
        assertNull(backend.brokenNotice.value)
        val next = PortraitState(updatedAtMs = 456)
        backend.save(next)
        assertEquals(next, backend.load())
    }
}
