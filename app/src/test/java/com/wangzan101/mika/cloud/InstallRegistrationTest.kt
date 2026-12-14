package com.wangzan101.mika.cloud

import com.wangzan101.mika.core.cloud.CloudHttpError
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.net.ProxyFailure
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class InstallRegistrationTest {
    @Test fun freshFingerprintTracksInstallKeyNotPhysicalDevice() {
        val generator = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val original = generator.generateKeyPair().public.encoded
        val afterWipe = generator.generateKeyPair().public.encoded
        assertEquals(installFingerprint(original), installFingerprint(original.copyOf()))
        assertNotEquals(installFingerprint(original), installFingerprint(afterWipe))
        assertEquals("c2f088368525c2e2b1c00e431e5cdf74751bd5c450ab0d53ede978beb55bfa89",
            installFingerprint(byteArrayOf(0, 1, -128, -1)))
    }

    @Test fun encryptedPayloadRetainsMatchingFingerprintAndPreservesLegacyToken() {
        val token = "A".repeat(43)
        val legacy = InstallCredential.decode(token.toByteArray()) { "b".repeat(64) }
        assertEquals(token, legacy.token)
        assertEquals("b".repeat(64), legacy.fingerprint)
        val current = InstallCredential(token, "c".repeat(64))
        val restored = InstallCredential.decode(current.encode()) { error("VC89 must not read ANDROID_ID") }
        assertEquals(token, restored.token)
        assertEquals(current.fingerprint, restored.fingerprint)
        assertFalse(restored.toString().contains(token))
        assertThrows(IllegalArgumentException::class.java) {
            InstallCredential.decode("v2:not-a-fingerprint:$token".toByteArray()) { error("no fallback") }
        }
    }

    @Test fun registrationErrorsRetainActionableStatusWithoutRemoteText() {
        for ((status, reason) in listOf(429 to "RATE_LIMITED", 409 to "DEVICE_FINGERPRINT_BOUND",
            409 to "DEVICE_KEY_BOUND", 503 to "CONTROL_STORAGE_UNAVAILABLE")) {
            val code = registrationError(CloudHttpError(status, reason))
            val message = checkNotNull(registrationMessage(code))
            assertTrue(message.contains("HTTP $status"))
            assertTrue(message.contains(reason))
        }
        val secret = "DO_NOT_ECHO_PRIVATE_DATA"
        val unexpected = registrationError(CloudHttpError(502, secret))
        assertFalse(unexpected.contains(secret))
        assertFalse(checkNotNull(registrationMessage("REGISTER_HTTP_500_$secret")).contains(secret))
        val network = registrationError(IOException(secret))
        assertEquals("REGISTER_NETWORK_FAILED", network)
        assertEquals(network, registrationError(ModelError.Network(IOException(secret))))
        assertEquals(network, registrationError(ModelError.Proxy(ProxyFailure.AuthFailed)))
        assertTrue(checkNotNull(registrationMessage(network)).contains("网络"))
        val local = assertThrows(RegistrationFailure::class.java) {
            registrationStep("REGISTER_STORAGE_FAILED") { throw IOException(secret) }
        }
        assertEquals("REGISTER_STORAGE_FAILED", registrationError(local))
        assertFalse(local.toString().contains(secret))
    }

    @Test fun concurrentStartupAndRefreshJoinOneAttemptThenPermitRetry() = runBlocking {
        val lane = RegistrationLane()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val startup = launch(start = CoroutineStart.UNDISPATCHED) {
            lane.run { calls++; release.await() }
        }
        val refresh = launch(start = CoroutineStart.UNDISPATCHED) { lane.run { calls++ } }
        assertFalse(refresh.isCompleted)
        release.complete(Unit)
        startup.join()
        refresh.join()
        assertEquals(1, calls)
        lane.run { calls++ }
        assertEquals(2, calls)
    }

    @Test fun cancellationDoesNotBecomeAnErrorOrSuppressPendingRetry() = runBlocking {
        val cancellation = CancellationException("cancel")
        assertSame(cancellation, assertThrows(CancellationException::class.java) {
            registrationError(cancellation)
        })
        assertSame(cancellation, assertThrows(CancellationException::class.java) {
            registrationStep("REGISTER_KEYSTORE_FAILED") { throw cancellation }
        })
        val lane = RegistrationLane()
        var retried = false
        val started = launch(start = CoroutineStart.UNDISPATCHED) {
            lane.run { CompletableDeferred<Unit>().await() }
        }
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) { lane.run { retried = true } }
        started.cancel()
        waiting.join()
        assertTrue(retried)
    }
}
