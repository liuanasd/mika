package com.wangzan101.mika.core.device

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DeviceAccessTest {
    private class Store(override val enabled: Boolean, override val localEnabled: Boolean) : DeviceAccessStore {
        override val credentialConfigured: Boolean get() = error("must not read legacy metadata")
        override val attemptBlocked: Boolean get() = error("must not read legacy metadata")
        override fun credential(): DeviceCredential? = error("must never load a lock-screen credential")
        override fun beginAttempt(credential: DeviceCredential): Boolean = error("must never reserve an unlock attempt")
        override fun beginLocalAttempt(): Boolean = error("must never reserve a local unlock")
        override fun completeAttempt(credential: DeviceCredential) = error("must never complete an unlock")
    }
    private class Port(var current: DeviceState = DeviceState(false, true, true, true, true, true)) : DeviceAccessPort {
        var wakes = 0
        var wakeChangesState = true
        var readError: Exception? = null
        override suspend fun state(): DeviceState { readError?.let { throw it }; return current }
        override suspend fun wake(): Boolean {
            wakes++
            if (wakeChangesState) current = current.copy(interactive = true)
            return true
        }
        override suspend fun dismiss(): Boolean = error("must never dismiss the keyguard")
        override suspend fun revealCredential(): Boolean = error("must never reveal a credential field")
        override suspend fun revealCredentialFallback(): Boolean = error("must never tap the keyguard")
        override suspend fun credentialReady(kind: CredentialKind): Boolean = error("must never inspect a credential field")
        override suspend fun detectedCredentialKind(): CredentialKind? = error("must never inspect credential kind")
        override suspend fun credentialDiagnostics(): List<String> = error("must never inspect credential details")
        override suspend fun enter(credential: DeviceCredential): Boolean = error("must never enter credentials")
    }

    @Test fun everyLegacyPermissionCombinationIsManualOnly() = runBlocking {
        for (remote in listOf(false, true)) for (local in listOf(false, true))
            for (secure in listOf(false, true)) for (interactive in listOf(false, true))
                for (helper in listOf(false, true)) for (firstUnlock in listOf(false, true)) {
                    val p = Port(DeviceState(interactive, true, true, secure, helper, firstUnlock))
                    val d = DeviceAccess(p, Store(remote, local))
                    for (r in listOf(d.unlock { error("must not consult source") }, d.unlockLocal { error("must not consult source") })) {
                        assertEquals("manual_unlock_required", r.status)
                        assertFalse(r.performedUnlock)
                        assertFalse(r.enabled)
                        assertFalse(r.credentialConfigured)
                        assertFalse(r.attemptBlocked)
                        assertNull(r.storedKind)
                        assertNull(r.detectedKind)
                        assertTrue(r.keyguardDiagnostics.isEmpty())
                    }
                    assertEquals(0, p.wakes)
                    assertTrue(p.current.deviceLocked)
                }
    }

    @Test fun concurrentLegacyCallsAreReadOnlyAndManualUnlockIsObserved() = runBlocking {
        val p = Port()
        val d = DeviceAccess(p, Store(true, true))
        val remote = async { d.unlock() }
        val local = async { d.unlockLocal() }
        assertEquals("manual_unlock_required", remote.await().status)
        assertEquals("manual_unlock_required", local.await().status)
        p.current = p.current.copy(interactive = true, keyguardShowing = false, deviceLocked = false)
        val r = d.unlockLocal()
        assertEquals("already_unlocked", r.status)
        assertFalse(r.performedUnlock)
        assertTrue(requireNotNull(r.state).ready)
        assertEquals(0, p.wakes)
    }

    @Test fun unknownStateFailsClosedAndCancellationPropagates() = runBlocking {
        val p = Port()
        val d = DeviceAccess(p, Store(true, true))
        p.readError = IllegalStateException("synthetic state failure")
        assertEquals("device_unavailable", d.unlock().status)
        assertNull(d.unlockLocal().state)
        p.readError = CancellationException("synthetic cancel")
        val e = runCatching { d.unlockLocal() }.exceptionOrNull()
        assertTrue(e is CancellationException)
        assertEquals(0, p.wakes)
    }

    @Test fun wakeRemainsSeparateAndIdempotent() = runBlocking {
        val p = Port()
        val d = DeviceAccess(p, Store(true, false), 1, 5)
        repeat(2) { assertEquals("awake", d.wake().status) }
        assertEquals(1, p.wakes)
        assertTrue(p.current.deviceLocked)
        assertFalse(p.current.ready)
        assertEquals("manual_unlock_required", d.unlock().status)
    }

    @Test fun wakeStillRequiresExistingRemotePermissionAndSystemEvidence() = runBlocking {
        val p = Port()
        assertEquals("disabled", DeviceAccess(p, Store(false, true)).wake().status)
        assertEquals(0, p.wakes)
        p.wakeChangesState = false
        assertEquals("wake_failed", DeviceAccess(p, Store(true, false), 1, 5).wake().status)
        assertEquals(1, p.wakes)
        assertTrue(p.current.deviceLocked)
    }

    @Test fun typeDetailsAreAbsentFromOrdinaryStateAndWakeResponses() = runBlocking {
        val d = DeviceAccess(Port(), Store(true, false))
        for (r in listOf(d.state(), d.wake(), d.unlock(), d.unlockLocal())) {
            assertNull(r.storedKind)
            assertNull(r.detectedKind)
            assertTrue(r.keyguardDiagnostics.isEmpty())
            assertFalse(r.toJson().containsKey("stored_kind"))
            assertFalse(r.toJson().containsKey("detected_kind"))
            assertFalse(r.toJson().containsKey("keyguard_diagnostics"))
            assertFalse(r.toJson().containsKey("message"))
            assertEquals("false", r.toJson()["enabled"].toString())
            assertEquals("false", r.toJson()["unlock_enabled"].toString())
            assertEquals("false", r.toJson()["credential_configured"].toString())
            assertEquals("false", r.toJson()["attempt_blocked"].toString())
            assertEquals(r.enabled.toString(), r.toJson()["wake_enabled"].toString())
        }
    }
    @Test fun legacyResultCannotExposeSecretMetadata() {
        val json = DeviceAccessResult("state", null, true, true, true,
            storedKind = CredentialKind.Pin, detectedKind = CredentialKind.Password,
            keyguardDiagnostics = listOf("synthetic")).toJson()
        assertEquals("false", json["enabled"].toString())
        assertEquals("true", json["wake_enabled"].toString())
        assertEquals("false", json["unlock_enabled"].toString())
        assertEquals("false", json["credential_configured"].toString())
        assertEquals("false", json["attempt_blocked"].toString())
        assertFalse(json.containsKey("stored_kind"))
        assertFalse(json.containsKey("detected_kind"))
        assertFalse(json.containsKey("keyguard_diagnostics"))
    }

    @Test fun wakePermissionIsRecheckedBeforeDispatch() = runBlocking {
        var reads = 0
        val store = object : DeviceAccessStore by Store(true, false) {
            override val enabled: Boolean get() = ++reads == 1
        }
        val p = Port()
        assertEquals("disabled", DeviceAccess(p, store).wake().status)
        assertEquals(0, p.wakes)
    }
}
