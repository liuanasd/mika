package com.wangzan101.mika.task

import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.DeliveryRecord
import com.wangzan101.mika.core.run.DeliveryState
import com.wangzan101.mika.core.run.Outbox
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.nio.file.Files

class FileOutboxStoreTest {
    @Test fun failedBatchWriteKeepsTheDiskAndMemoryAtThePreviousCommittedState() = runTest {
        val dir = Files.createTempDirectory("mika-outbox-failure").toFile()
        try {
            val file = dir.resolve("outbox.json")
            val peer = ChannelPeer("wechat", "owner", "thread")
            val previous = DeliveryRecord(peer, Delivery.Notice("earlier", "thread", "hello"), DeliveryState.Delivered)
            val store = FileOutboxStore(file)
            // Only Pending may create a receipt. Follow the same transitions as the live sender.
            assertThrows(IllegalStateException::class.java) { store.save(previous) }
            store.save(previous.copy(state = DeliveryState.Pending))
            store.save(previous.copy(state = DeliveryState.Attempting))
            store.save(previous)
            val disk = file.readText()
            val result = Delivery.Result("result:1", "thread", "截图")
            val image = Delivery.Image("result:1:image:0", "thread", "content://downloads/1", "screen.png", 12L)
            // Make the temporary output unwritable without changing the last committed file.
            assertTrue(dir.resolve("outbox.json.tmp").mkdir())
            val outbox = Outbox(store)
            try {
                outbox.prepare(peer, listOf(result, image))
                fail("the batch must not be considered prepared when persistence fails")
            } catch (_: IOException) { }
            assertEquals(listOf(previous), store.all())
            assertEquals(disk, file.readText())
            assertEquals(listOf(previous), FileOutboxStore(file).all())
            assertTrue(dir.resolve("outbox.json.tmp").delete())
            // An IO failure fences this writer, even when its temporary file becomes writable.
            assertFalse(store.available)
            assertThrows(IllegalStateException::class.java) {
                store.save(DeliveryRecord(peer, result, DeliveryState.Pending))
            }
            assertEquals(disk, file.readText())
            val reopened = FileOutboxStore(file)
            assertTrue(reopened.available)
            Outbox(reopened).prepare(peer, listOf(result, image))
            assertEquals(listOf(previous, DeliveryRecord(peer, result, DeliveryState.Pending),
                DeliveryRecord(peer, image, DeliveryState.Pending)), reopened.all())
            val restored = Outbox(FileOutboxStore(file))
            assertEquals(listOf(previous, DeliveryRecord(peer, result, DeliveryState.Uncertain),
                DeliveryRecord(peer, image, DeliveryState.Uncertain)), restored.records())
            assertTrue(restored.pendingRecovery().isEmpty())
            try {
                restored.prepare(peer, listOf(result, image))
                fail("cannot reserve a previous process's batch twice")
            } catch (_: IllegalStateException) { }
        } finally { dir.deleteRecursively() }
    }

    @Test fun textAndImageBatchSurvivesRestartWithTheExportIdentity() {
        val dir = Files.createTempDirectory("mika-image-outbox").toFile()
        try {
            val file = dir.resolve("outbox.json")
            val peer = ChannelPeer("wechat", "owner", "thread")
            val records = listOf(
                DeliveryRecord(peer, Delivery.Result("result:1", "thread", "截图"), DeliveryState.Delivered),
                DeliveryRecord(peer, Delivery.Image("result:1:image:0", "thread", "content://downloads/1", "screen.png", 12L, "a".repeat(64)), DeliveryState.Attempting),
                DeliveryRecord(peer, Delivery.Image("result:1:image:1", "thread", "content://downloads/2", "photo.jpg", 24L), DeliveryState.Pending),
            )
            val store = FileOutboxStore(file)
            store.saveAll(records.map { it.copy(state = DeliveryState.Pending) })
            store.saveAll(records.take(2).map { it.copy(state = DeliveryState.Attempting) })
            store.save(records.first())
            assertEquals(records, store.all())
            val reopened = FileOutboxStore(file)
            val sealed = listOf(records.first()) + records.drop(1).map { it.copy(state = DeliveryState.Uncertain) }
            assertEquals(sealed, reopened.all()) // includes peer, URI, digest, length and receipt ID
            val disk = file.readText()
            assertThrows(IllegalStateException::class.java) { reopened.save(records.last()) }
            assertThrows(IllegalStateException::class.java) {
                reopened.save(sealed[1].copy(peer = peer.copy(peerId = "other")))
            }
            assertEquals(sealed, reopened.all())
            assertEquals(disk, file.readText())
        } finally { dir.deleteRecursively() }
    }

    @Test fun attemptingDeliverySurvivesRestartWithoutLosingItsIdentity() {
        val dir = Files.createTempDirectory("mika-outbox").toFile()
        try {
            val file = dir.resolve("outbox.json")
            val peer = ChannelPeer("local", "owner", "thread")
            val delivery = Delivery.Result("result:1", "thread", "回答", title = "任务完成")
            val store = FileOutboxStore(file)
            val attempting = DeliveryRecord(peer, delivery, DeliveryState.Attempting)
            assertThrows(IllegalStateException::class.java) { store.save(attempting) }
            store.save(attempting.copy(state = DeliveryState.Pending))
            store.save(attempting)
            assertEquals(attempting, store.get(delivery.id))
            val reopened = FileOutboxStore(file)
            val restored = attempting.copy(state = DeliveryState.Uncertain)
            assertEquals(restored, reopened.get(delivery.id))
            assertThrows(IllegalStateException::class.java) { reopened.save(attempting) }
            assertThrows(IllegalStateException::class.java) {
                reopened.save(restored.copy(delivery = delivery.copy(text = "different")))
            }
            assertEquals(restored, FileOutboxStore(file).get(delivery.id))
        } finally { dir.deleteRecursively() }
    }
}
