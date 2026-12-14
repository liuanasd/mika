package com.wangzan101.mika.hotupdate

import com.wangzan101.mika.core.hotupdate.Ed25519Pure
import com.wangzan101.mika.core.hotupdate.Ed25519Verifier.sha256Hex
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred

/**
 * Process-local verification only. Not a clock service, transport or production authority.
 * The caller must independently approve the issuer, all APK pins, and a hardware rate-error
 * bound for elapsedRealtime (including suspend). There is deliberately no default for that bound.
 */
internal class BannerTimeWitness(
    witnessSpki: ByteArray,
    expectedFingerprint: String,
    resourceKeys: List<BannerKey>,
    private val maxDriftPpm: Int,
    private val elapsedRealtimeMs: () -> Long,
) : BannerTime {
    private val publicKey: ByteArray
    private val random = SecureRandom()
    private data class Challenge(val nonce: ByteArray, val sent: Long)
    private data class Sample(val utcMs: Long, val errorMs: Int, val sent: Long, val received: Long)
    private var lastTick: Long? = null
    private var pending: Challenge? = null
    private var sample: Sample? = null
    private enum class Use { NONE, CONFIRMED_ONLY, CURRENT }
    private var use = Use.NONE
    private var changed = CompletableDeferred<Unit>()

    private fun notifyReaders() {
        val previous = changed
        changed = CompletableDeferred()
        previous.complete(Unit)
    }

    init {
        require(maxDriftPpm in 1..1000)
        val der = witnessSpki.copyOf()
        require(der.size == 44 && sha256Hex(der) == expectedFingerprint)
        publicKey = Ed25519Pure.decodeRawPublicKey(Base64.getEncoder().encodeToString(der))
        require(Ed25519Pure.isValidPublicKey(publicKey))
        require(resourceKeys.size in 1..2)
        for (key in resourceKeys) {
            val resource = Base64.getDecoder().decode(key.spkiBase64)
            require(resource.size == 44 && sha256Hex(resource) == key.fingerprint)
            require(!resource.contentEquals(der))
        }
    }

    /** No downloads or trials while refreshing. A previously acknowledged local banner
     * may still use the exact prior signed sample until its original conservative deadline. */
    @Synchronized fun challenge(): ByteArray? {
        pending = null
        val nonce = ByteArray(32).also { random.nextBytes(it) }
        val sent = tick() ?: return null
        pending = Challenge(nonce, sent)
        if (use == Use.CURRENT) {
            use = Use.CONFIRMED_ONLY
            notifyReaders()
        }
        return REQUEST + nonce
    }

    /** Burn the challenge on the first attempt, including malformed, wrong-key or stale responses.
     * Response: nonce[32] || UTC floor seconds u64BE || max error ms u32BE || Ed25519[64].
     */
    @Synchronized fun accept(response: ByteArray): Boolean {
        val challenge = pending ?: return false
        pending = null
        use = Use.NONE
        return try {
            checkResponse(challenge, response).also { if (it) use = Use.CURRENT }
        } finally {
            // Even a bad reply is different from a still-pending network refresh.
            notifyReaders()
        }
    }

    private fun checkResponse(challenge: Challenge, response: ByteArray): Boolean {
        if (response.size != 108) return false
        val snapshot = response.copyOf()
        val body = snapshot.copyOfRange(0, 44)
        if (!MessageDigest.isEqual(challenge.nonce, body.copyOfRange(0, 32))) return false
        if (!Ed25519Pure.verify(REPLY + body, snapshot.copyOfRange(44, 108), publicKey)) return false
        val buffer = ByteBuffer.wrap(body)
        val seconds = buffer.getLong(32)
        val error = buffer.getInt(40)
        if (seconds !in 1..MAX_SECOND || error !in 1..1000) return false
        val received = tick() ?: return false // include local verification cost in round trip
        if (!within(received - challenge.sent, MAX_RTT_MS)) return false
        val candidate = Sample(seconds * 1000, error, challenge.sent, received)
        val interval = project(candidate, received) ?: return false
        val prior = sample?.let { project(it, received) }
        if (prior != null && (interval.last < prior.first || interval.first > prior.last)) return false
        sample = candidate
        return true
    }

    override fun bounds(): LongRange? = reading(confirmed = false)?.utc

    @Synchronized override fun reading(confirmed: Boolean): BannerReading? {
        val now = tick() ?: return null
        if (use == Use.NONE || !confirmed && use != Use.CURRENT) return null
        val current = sample ?: return null
        val ms = project(current, now)
        if (ms == null) {
            discard()
            return null
        }
        // The age bound includes the worst drift over the full lifetime. Never start
        // a fresh 120 s timer on refresh, app resume, re-entry or a failed request.
        val remaining = MAX_AGE_MS - (now - current.received) - uncertainty(MAX_AGE_MS)
        val seconds = (ms.first / 1000)..((ms.last + 999) / 1000)
        return BannerReading(seconds, remaining.coerceAtLeast(0), changed)
    }

    private fun discard() {
        sample = null
        use = Use.NONE
        notifyReaders()
    }

    private fun tick(): Long? {
        val t = try { elapsedRealtimeMs() } catch (_: Exception) { null }
        if (t == null || t < 0L || t < (lastTick ?: 0L)) {
            pending = null
            lastTick = null
            discard()
            return null
        }
        lastTick = t
        return t
    }

    // Only call for bounded deltas. Two ticks of quantization plus the worst slow-clock drift,
    // rounded up. maxDriftPpm describes the local rate relative to physical elapsed time.
    private fun uncertainty(delta: Long): Long {
        val denominator = 1_000_000L - maxDriftPpm
        return 2 + ((delta + 2) * maxDriftPpm + denominator - 1) / denominator
    }

    private fun within(delta: Long, limit: Long) = delta in 0..limit && delta + uncertainty(delta) <= limit

    private fun project(s: Sample, now: Long): LongRange? {
        val age = now - s.received
        if (!within(age, MAX_AGE_MS)) return null
        val sinceRequest = now - s.sent // <= 125,000; tick() only accepts nonnegative monotonic values
        val drift = uncertainty(sinceRequest)
        // Signing happened between send and receive. Never assume a symmetric network.
        // Exact UTC at the witness may be anywhere within the signed second plus its error.
        val earliest = s.utcMs - s.errorMs + age - drift
        val latest = s.utcMs + 1000 + s.errorMs + sinceRequest + drift
        if (earliest < 1000L || latest > MAX_SECOND * 1000L) return null
        return earliest..latest
    }

    private companion object {
        val REQUEST = "MIKA-BANNER-TIME-CHALLENGE-V1\u0000".toByteArray(Charsets.US_ASCII)
        val REPLY = "MIKA-BANNER-TIME-WITNESS-V1\u0000".toByteArray(Charsets.US_ASCII)
        const val MAX_SECOND = 253_402_300_799L
        const val MAX_RTT_MS = 5_000L
        const val MAX_AGE_MS = 120_000L
    }
}
