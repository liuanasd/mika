package com.wangzan101.mika.hotupdate

import com.wangzan101.mika.core.hotupdate.Ed25519Pure
import com.wangzan101.mika.core.hotupdate.Ed25519Verifier.sha256Hex
import java.util.Base64
import kotlinx.coroutines.Deferred

/** No Date header, wall clock, build date or unauthenticated network clock fallback. */
internal fun interface BannerTime {
    /** The independent authority must bound the current UTC second, or return null. */
    fun bounds(): LongRange?

    // No alternate clock. Only the signed witness can retain a limited confirmed-slot lease.
    // A trusted instant alone proves no future display lifetime.
    fun reading(confirmed: Boolean): BannerReading? = bounds()?.let { BannerReading(it, 0) }
}

internal data class BannerReading(
    val utc: LongRange,
    val holdMs: Long,
    val changed: Deferred<Unit>? = null,
)

internal data class BannerKey(val spkiBase64: String, val fingerprint: String, val sequences: LongRange)
internal data class VerifiedBanner(
    val sequence: Long,
    val manifestHash: String,
    val releaseId: String,
    val text: String,
    val issuedAt: Long,
    val expiresAt: Long,
)

/** One resource family. Never parse remote data to choose an origin, key or executable behavior. */
internal class StatusBannerV2(
    private val packageName: String,
    private val versionCode: Int,
    private val floor: Long,
    keys: List<BannerKey>,
    private val time: BannerTime,
) {
    private data class Pin(val id: String, val sequences: LongRange, val raw: ByteArray)

    private val pins = keys.map { key ->
        val der = canonical64(key.spkiBase64, 44)
        require(der.size == 44 && sha256Hex(der) == key.fingerprint)
        val raw = Ed25519Pure.decodeRawPublicKey(key.spkiBase64)
        require(Ed25519Pure.isValidPublicKey(raw))
        require(key.sequences.first in 1..MAX_SEQUENCE && key.sequences.last in key.sequences.first..MAX_SEQUENCE)
        Pin(key.fingerprint, key.sequences, raw)
    }.sortedBy { it.sequences.first }

    init {
        require(packageName == DEV_PACKAGE && versionCode > 0 && floor in 1..MAX_SEQUENCE)
        require(pins.size in 1..2)
        require(pins.zipWithNext().all { (a, b) -> a.id != b.id && a.sequences.last < b.sequences.first })
    }

    private fun reading(confirmed: Boolean): BannerReading? = time.reading(confirmed)?.takeIf {
        !it.utc.isEmpty() && it.utc.first >= 1 && it.utc.last <= MAX_SECOND
    }

    fun hasLease(confirmed: Boolean): Boolean = (reading(confirmed)?.holdMs ?: 0L) > 0

    fun displayLease(banner: VerifiedBanner, trial: Boolean): BannerReading? {
        val proof = reading(!trial) ?: return null
        if (proof.utc.first < banner.issuedAt) return null
        val untilExpiry = (banner.expiresAt - proof.utc.last - 1) * 1000
        val hold = minOf(untilExpiry, proof.holdMs)
        return if (hold > 0) proof.copy(holdMs = hold) else null
    }

    fun verify(bytes: ByteArray): VerifiedBanner = verify(bytes, confirmed = false)

    /** For the journal's previously confirmed refs only, never staging, trials or promotion. */
    fun verifyConfirmed(bytes: ByteArray): VerifiedBanner = verify(bytes, confirmed = true)

    /** A single bounded snapshot; only parse the signed manifest after the signature is valid. */
    private fun verify(bytes: ByteArray, confirmed: Boolean): VerifiedBanner {
        require(bytes.size in 1..MAX_ENVELOPE)
        val env = Scalars(bytes.copyOf(), envelope = true).read()
        val manifest = canonical64(env.string("manifest_b64"), 16 * 1024)
        val signature = canonical64(env.string("signature_b64"), 64)
        val payload = canonical64(env.string("payload_b64"), 48 * 1024)
        require(env.isEmpty() && signature.size == 64)
        val signed = DOMAIN + manifest
        val pin = pins.single { Ed25519Pure.verify(signed, signature, it.raw) }
        val m = Scalars(manifest).read()
        require(m.number("version") == 2L && m.string("resource") == "status-banner")
        require(m.string("package_name") == packageName && m.string("channel") == "dev")
        val low = m.number("min_version_code")
        val high = m.number("max_version_code")
        require(low <= versionCode && high >= versionCode && high <= Int.MAX_VALUE)
        require(m.string("key_id") == pin.id)
        val id = m.string("release_id")
        require(RELEASE.matches(id) && !id.equals("builtin", ignoreCase = true))
        val sequence = m.number("sequence")
        require(sequence >= floor && sequence in pin.sequences)
        val issued = m.number("issued_at")
        val expires = m.number("expires_at")
        require(expires <= MAX_SECOND && expires - issued in 1..86_400L)
        require(m.number("payload_size") == payload.size.toLong())
        require(m.string("payload_sha256") == sha256Hex(payload) && m.isEmpty())
        val p = Scalars(payload).read()
        val text = p.string("bannerText")
        require(p.isEmpty() && text.codePointCount(0, text.length) in 1..80)
        require(!text.first().isWhitespace() && !text.last().isWhitespace())
        var pos = 0
        while (pos < text.length) {
            val cp = text.codePointAt(pos)
            require(!Character.isISOControl(cp) && cp !in 0x2028..0x2029)
            require(Character.getType(cp) != Character.FORMAT.toInt())
            pos += Character.charCount(cp)
        }
        val now = requireNotNull(reading(confirmed)).utc
        require(now.first >= issued && now.last < expires)
        return VerifiedBanner(sequence, sha256Hex(manifest), id, text, issued, expires)
    }

    private fun MutableMap<String, Any>.string(key: String) = remove(key) as String
    private fun MutableMap<String, Any>.number(key: String) = remove(key) as Long

    private fun canonical64(value: String, limit: Int): ByteArray {
        require(value.length in 4..((limit + 2) / 3 * 4))
        val decoded = Base64.getDecoder().decode(value)
        require(decoded.size <= limit && Base64.getEncoder().encodeToString(decoded) == value)
        return decoded
    }

    companion object {
        const val MAX_ENVELOPE = 96 * 1024
        const val DEV_PACKAGE = "com.wangzan101.mika.dev"
        const val MAX_SEQUENCE = 9_007_199_254_740_991L
        private const val MAX_SECOND = 253_402_300_799L
        private val DOMAIN = "MIKA-RESOURCE-MANIFEST-V2\u0000".toByteArray(Charsets.US_ASCII)
        private val RELEASE = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
    }
}

/** Restricted v2 JSON: only one flat object of strings and canonical positive decimal integers.
 * Parse keys before insertion to reject duplicates including escaped aliases, never last-key-wins.
 * The outer transport additionally requires literal unescaped ASCII names and values. */
private class Scalars(bytes: ByteArray, private val envelope: Boolean = false) {
    private val s = bytes.decodeToString(throwOnInvalidSequence = true)
    private var pos = 0
    private fun space() { while (pos < s.length && s[pos] in " \t\r\n") pos++ }

    fun read(): MutableMap<String, Any> {
        val obj = mutableMapOf<String, Any>()
        space()
        require(s[pos++] == '{')
        while (true) {
            space()
            val key = string()
            require(key.length <= 32 && key !in obj && obj.size < 13)
            space()
            require(s[pos++] == ':')
            space()
            obj[key] = if (s[pos] == '"') string() else {
                require(!envelope && s[pos] in '1'..'9')
                val start = pos++
                while (pos < s.length && s[pos] in '0'..'9') pos++
                require(pos - start <= 16)
                s.substring(start, pos).toLong()
            }
            space()
            if (s[pos] == '}') break
            require(s[pos++] == ',')
        }
        pos++
        space()
        require(pos == s.length)
        return obj
    }

    private fun string(): String {
        require(s[pos++] == '"')
        val out = StringBuilder()
        while (true) {
            val c = s[pos++]
            if (c == '"') break
            require(c >= ' ' && (!envelope || c <= '~'))
            if (c != '\\') out.append(c) else {
                require(!envelope)
                when (val escaped = s[pos++]) {
                    '"', '/', '\\' -> out.append(escaped)
                    'u' -> {
                        var value = 0
                        repeat(4) {
                            val h = s[pos++]
                            require(h in '0'..'9' || h in 'a'..'f' || h in 'A'..'F')
                            value = value * 16 + h.digitToInt(16)
                        }
                        out.append(value.toChar())
                    }
                    // Other legal JSON escapes expand to control characters, forbidden in all fields.
                    else -> error("Invalid character in status resource")
                }
            }
        }
        return out.toString().also {
            if (!envelope) it.encodeToByteArray(throwOnInvalidSequence = true)
        }
    }
}

/** Production entry point. Enabling requires a reviewed APK change, not a server flag. */
internal object ApprovedBannerBuild {
    private val keys = emptyList<BannerKey>()
    private const val floor = 0L // deliberately not a valid production sequence
    private val authority: BannerTime? = null

    fun verifierFor(packageName: String, versionCode: Int): StatusBannerV2? {
        val time = authority ?: return null
        if (keys.isEmpty() || packageName != StatusBannerV2.DEV_PACKAGE) return null
        return StatusBannerV2(packageName, versionCode, floor, keys, time)
    }
}
