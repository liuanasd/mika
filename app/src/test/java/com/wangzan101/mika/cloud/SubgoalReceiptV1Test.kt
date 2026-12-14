package com.wangzan101.mika.cloud

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubgoalReceiptV1Test {

    @Test
    fun ledgerDeduplicatesEntitiesAndComputesHonestVerdict() {
        val ledger = SubgoalReceiptLedger(
            listOf(
                SubgoalSpec("deliver_cpp", requiredCount = 2),
                SubgoalSpec("deliver_android", requiredCount = 1),
            ),
        )
        assertEquals("FALSE_DONE", ledger.verdict())

        val first = ledger.record("deliver_cpp", "job_001")
        assertEquals(SubgoalReceiptV1.VERIFIED, first.status)
        assertEquals(1, ledger.verifiedCount("deliver_cpp"))
        assertEquals(JsonPrimitive("deliver_cpp"), first.toJson()["subgoal_id"])
        assertEquals(JsonPrimitive("job_001"), first.toJson()["entity_key"])

        // Duplicate delivery to the same entity must not double-count.
        val dup = ledger.record("deliver_cpp", "job_001")
        assertEquals(SubgoalReceiptV1.DUPLICATE, dup.status)
        assertEquals(1, ledger.verifiedCount("deliver_cpp"))
        assertTrue(ledger.hasVerified("deliver_cpp", "job_001"))

        val failed = ledger.record("deliver_cpp", "job_002", verified = false)
        assertEquals(SubgoalReceiptV1.FAILED, failed.status)
        assertEquals(1, ledger.verifiedCount("deliver_cpp"))
        assertFalse(ledger.hasVerified("deliver_cpp", "job_002"))

        assertEquals(SubgoalReceiptV1.VERIFIED, ledger.record("deliver_cpp", "job_002").status)
        assertEquals("PARTIAL_DONE", ledger.verdict())

        assertEquals(SubgoalReceiptV1.VERIFIED, ledger.record("deliver_android", "job_003").status)
        assertEquals("VERIFIED_DONE", ledger.verdict())
        assertEquals(3, ledger.totalVerified())
    }

    @Test
    fun folderEditWindowHasNoArtificialDelayAndDoesNotExpireAt35Seconds() = runTest {
        val batch = requireNotNull(FolderBatch.ofCounts(listOf(5, 5, 5)))
        val unheld = FolderEditWindow(batch)
        assertNull(unheld.await { true })

        val held = FolderEditWindow(batch)
        assertTrue(held.hold())
        val deferred = async { held.await { true } }
        delay(60_000)
        assertFalse(deferred.isCompleted)
        assertTrue(held.submit(SETTLE_GROUPS))
        assertEquals(SETTLE_GROUPS, deferred.await())
    }
}
