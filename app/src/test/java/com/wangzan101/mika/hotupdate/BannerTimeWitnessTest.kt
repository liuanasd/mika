package com.wangzan101.mika.hotupdate

import com.wangzan101.mika.core.hotupdate.Ed25519Pure
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class BannerTimeWitnessTest {
    // Published RFC 8032 §7.1 TEST 2, never the TEST 1 resource key; no production material.
    private val vector = "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb"
        .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val spki = Base64.getDecoder().decode("MCowBQYDK2VwAyEAPUAXw+hDiVqStwqnTRt+vJyYLM8uxJaMwM1V8Sr0Zgw=")
    private val fingerprint = "deb2ded39dc26fce0e6085b6fc34bf6b5941913bbfe2ea614113cff9e004c170"
    private val request = "MIKA-BANNER-TIME-CHALLENGE-V1\u0000".toByteArray()
    private val reply = "MIKA-BANNER-TIME-WITNESS-V1\u0000"
    private var t = 1_000L
    private val utc = BannerFixture.NOW
    private fun witness(ppm: Int = 1000) = BannerTimeWitness(spki, fingerprint, listOf(BannerFixture.key), ppm) { t }
    private fun signed(challenge: ByteArray, seconds: Long = utc, error: Int = 100,
                       domain: String = reply, signingVector: ByteArray = vector): ByteArray {
        assertEquals(request.size + 32, challenge.size)
        assertArrayEquals(request, challenge.take(request.size).toByteArray())
        val body = ByteBuffer.allocate(44).put(challenge, request.size, 32).putLong(seconds).putInt(error).array()
        return body + Ed25519Pure.sign(domain.toByteArray() + body, signingVector)
    }

    @Test fun exactWireConservativeBoundsAndRealBannerVerifier() {
        val input = spki.copyOf()
        val w = BannerTimeWitness(input, fingerprint, listOf(BannerFixture.key), 1000) { t }
        input.fill(0)
        val verifier = BannerFixture.verifier(time = w)
        val data = BannerFixture.envelope()
        assertNull(w.bounds())
        assertThrows(Exception::class.java) { verifier.verify(data) }
        val r = signed(w.challenge()!!)
        assertEquals(108, r.size)
        t += 250
        assertTrue(w.accept(r))
        assertEquals((utc - 1)..(utc + 2), w.bounds())
        assertEquals(41L, verifier.verify(data).sequence)
        t += 60_000
        assertEquals((utc + 59)..(utc + 62), w.bounds())
        assertThrows(Exception::class.java) {
            verifier.verify(BannerFixture.envelope { it.replace("1797203600", (utc + 62).toString()) })
        }
        assertNull(ApprovedBannerBuild.verifierFor(StatusBannerV2.DEV_PACKAGE, 89))
    }

    @Test fun sameResourcePinWrongSpkiAndUndeclaredDriftAreRejected() {
        val resource = BannerFixture.key
        val same = resource.copy(spkiBase64 = Base64.getEncoder().encodeToString(spki), fingerprint = fingerprint)
        for (keys in listOf(emptyList(), listOf(same), listOf(resource, same), listOf(resource.copy(fingerprint = fingerprint)))) {
            assertThrows(IllegalArgumentException::class.java) {
                BannerTimeWitness(spki, fingerprint, keys, 1000) { t }
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            BannerTimeWitness(spki, resource.fingerprint, listOf(resource), 1000) { t }
        }
        assertThrows(IllegalArgumentException::class.java) {
            BannerTimeWitness(spki.copyOfRange(12, 44), fingerprint, listOf(resource), 1000) { t }
        }
        for (ppm in listOf(0, -1, 1001, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { witness(ppm) }
        }
    }

    @Test fun replacingChallengeBurnsOldNonceAndMalformedAnswerBurnsCurrentOne() {
        val w = witness()
        val first = w.challenge()!!
        val second = w.challenge()!!
        assertFalse(first.contentEquals(second))
        assertFalse(w.accept(signed(first)))
        assertFalse(w.accept(signed(second)))
        val valid = signed(w.challenge()!!)
        assertTrue(w.accept(valid))
        val before = w.bounds()
        t += 1_000
        assertFalse(w.accept(valid))
        assertNotEquals(before, w.bounds()) // a duplicate did not refresh the sample age
        val fresh = signed(w.challenge()!!)
        assertNull(w.bounds())
        assertFalse(w.accept(fresh + 0.toByte()))
        assertFalse(w.accept(fresh))
        assertNull(w.bounds())
        val restarted = witness()
        assertNull(restarted.bounds())
        assertFalse(restarted.accept(valid))
        restarted.challenge()
        assertFalse(restarted.accept(valid))
    }

    @Test fun wrongDomainWrongKeyCorruptionAndWrongSizeCannotEstablishTime() {
        val w = witness()
        val other = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertFalse(w.accept(signed(w.challenge()!!, domain = "MIKA-RESOURCE-MANIFEST-V2\u0000")))
        assertFalse(w.accept(signed(w.challenge()!!, domain = reply.dropLast(1))))
        assertFalse(w.accept(signed(w.challenge()!!, signingVector = other)))
        for (pos in listOf(0, 32, 43, 107)) {
            val r = signed(w.challenge()!!)
            r[pos] = (r[pos].toInt() xor 1).toByte()
            assertFalse(w.accept(r))
        }
        assertFalse(w.accept(signed(w.challenge()!!).copyOf(107)))
        assertNull(w.bounds())
    }

    @Test fun outOfRangeSignedFieldsNeverClampOrWrap() {
        val w = witness()
        for (seconds in listOf(Long.MIN_VALUE, -1L, 0L, 1L, 253402300799L, 253402300800L, Long.MAX_VALUE)) {
            assertFalse(w.accept(signed(w.challenge()!!, seconds)))
        }
        for (error in listOf(Int.MIN_VALUE, -1, 0, 1001, Int.MAX_VALUE)) {
            assertFalse(w.accept(signed(w.challenge()!!, error = error)))
        }
        assertTrue(w.accept(signed(w.challenge()!!, error = 1000)))
        assertEquals((utc - 2)..(utc + 3), w.bounds())
    }

    @Test fun driftAndClockQuantizationCountAgainstRttAndLifetime() {
        val w = witness()
        val r = signed(w.challenge()!!)
        t += 4_993
        assertTrue(w.accept(r)) // 4993 + 2 + ceil(4995 / 999) = 5000
        assertEquals((utc - 1)..(utc + 7), w.bounds())
        t += 119_878
        assertNotNull(w.bounds())
        t++
        assertNull(w.bounds())
        assertFalse(w.accept(r))
        val late = signed(w.challenge()!!)
        t += 4_994
        assertFalse(w.accept(late))
        assertFalse(w.accept(late))
        assertNull(w.bounds())
    }

    @Test fun clockFailureRollbackOverflowAndDisjointRefreshInvalidateTheEstimate() {
        var fail = false
        val w = BannerTimeWitness(spki, fingerprint, listOf(BannerFixture.key), 1000) {
            if (fail) error("clock unavailable")
            t
        }
        assertTrue(w.accept(signed(w.challenge()!!)))
        fail = true
        assertNull(w.bounds())
        assertNull(w.challenge())
        fail = false
        assertNull(w.bounds())
        assertTrue(w.accept(signed(w.challenge()!!)))
        t--
        assertNull(w.bounds())
        t++
        assertNull(w.bounds())
        assertTrue(w.accept(signed(w.challenge()!!)))
        assertFalse(w.accept(signed(w.challenge()!!, seconds = utc + 3600)))
        assertNull(w.bounds())
        assertTrue(w.accept(signed(w.challenge()!!)))
        val pending = signed(w.challenge()!!)
        t--
        assertFalse(w.accept(pending))
        t = -1L
        assertNull(w.challenge())
        t = 0
        val huge = signed(w.challenge()!!)
        t = Long.MAX_VALUE
        assertFalse(w.accept(huge))
        assertNull(w.bounds())
    }

    @Test fun twoConcurrentAnswersCannotBothSpendTheNonce() {
        val w = witness()
        val receipt = signed(w.challenge()!!)
        val start = CountDownLatch(1)
        val accepted = AtomicInteger()
        val workers = List(2) { thread {
            start.await()
            if (w.accept(receipt)) accepted.incrementAndGet()
        } }
        start.countDown()
        workers.forEach { it.join() }
        assertEquals(1, accepted.get())
        assertNotNull(w.bounds())
    }
}
