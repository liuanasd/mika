package com.wangzan101.mika.hotupdate

import com.wangzan101.mika.core.hotupdate.Ed25519Pure
import com.wangzan101.mika.core.hotupdate.Ed25519Verifier.sha256Hex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Base64

/** RFC 8032 §7.1 TEST 1 published vector, only in the test source set. No production key. */
internal object BannerFixture {
    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val vector = hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
    const val ID = "06e3fd8fda29bb60ab59557de61edb0aecdb231134be30e75b455f8e1b792fa9"
    val key = BannerKey("MCowBQYDK2VwAyEA11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo=", ID, 1L..100L)
    const val NOW = 1797200010L
    // Fixed virtual authority, including an explicit test-only display lifetime.
    private val fixed = object : BannerTime {
        override fun bounds() = NOW..NOW
        override fun reading(confirmed: Boolean) = BannerReading(bounds(), 120_000)
    }
    fun verifier(code: Int = 89, floor: Long = 40, keys: List<BannerKey> = listOf(key),
                 time: BannerTime = fixed) =
        StatusBannerV2(StatusBannerV2.DEV_PACKAGE, code, floor, keys, time)
    fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    fun envelope(
        sequence: Long = 41,
        payload: ByteArray = """{"bannerText":"TEST ONLY 说明"}""".toByteArray(),
        domain: String = "MIKA-RESOURCE-MANIFEST-V2\u0000",
        change: (String) -> String = { it },
    ): ByteArray {
        val m = change("""{"version":2,"resource":"status-banner","package_name":"com.wangzan101.mika.dev","channel":"dev","min_version_code":89,"max_version_code":94,"key_id":"$ID","release_id":"fixture-only-${sequence - 40}","sequence":$sequence,"issued_at":1797200000,"expires_at":1797203600,"payload_size":${payload.size},"payload_sha256":"${sha256Hex(payload)}"}""").toByteArray()
        val sig = Ed25519Pure.sign(domain.toByteArray() + m, vector)
        return """{"manifest_b64":"${encode(m)}","signature_b64":"${encode(sig)}","payload_b64":"${encode(payload)}"}""".toByteArray()
    }
}

class StatusBannerV2Test {
    private val verifier = BannerFixture.verifier()
    private val good = BannerFixture.envelope()
    private fun reject(bytes: ByteArray) {
        assertThrows(Exception::class.java) { verifier.verify(bytes) }
    }

    @Test fun exactOpenSslVectorMatchesAndOnlyAcceptsBoundedTrustedTime() {
        assertEquals("fb6c767810f61200a683b7bc6a168c80858a167ac2a105181d0f33c7a49fbb25", sha256Hex(good))
        assertEquals("TEST ONLY 说明", verifier.verify(good).text)
        assertEquals(41L, BannerFixture.verifier(code = 94, floor = 41).verify(good).sequence)
        for (bounds in listOf(null, 0L..0L, 9L..1L, 1797199999L..1797200000L,
            1797200010L..1797203600L, 1797203600L..1797203600L)) {
            assertThrows(Exception::class.java) { BannerFixture.verifier(time = BannerTime { bounds }).verify(good) }
        }
        assertEquals(41L, BannerFixture.verifier(time = BannerTime { 1797200000L..1797203599L }).verify(good).sequence)
    }

    @Test fun thisBuildHasNoDeliveryPermissionOrTimeFallback() {
        assertNull(ApprovedBannerBuild.verifierFor(StatusBannerV2.DEV_PACKAGE, 89))
        assertNull(ApprovedBannerBuild.verifierFor("com.wangzan101.mika", 89))
    }

    @Test fun wrongPackageBuildPinOverlapAndFloorAreClosed() {
        val k = BannerFixture.key
        for (keys in listOf(emptyList(), listOf(k, k), listOf(k, k, k), listOf(k.copy(fingerprint = "0".repeat(64))),
            listOf(k.copy(sequences = 41L..40L)), listOf(k.copy(spkiBase64 = HotUpdateKeys.PINNED_ED25519_PUBLIC_KEY_B64)))) {
            assertThrows(Exception::class.java) { BannerFixture.verifier(keys = keys) }
        }
        assertThrows(Exception::class.java) { StatusBannerV2("com.wangzan101.mika", 89, 1, listOf(k)) { null } }
        assertThrows(Exception::class.java) { BannerFixture.verifier(keys = listOf(k.copy(sequences = 42L..100L))).verify(good) }
        assertThrows(Exception::class.java) { BannerFixture.verifier(floor = 42).verify(good) }
        for (code in listOf(88, 95)) assertThrows(Exception::class.java) { BannerFixture.verifier(code = code).verify(good) }
    }

    @Test fun transportOnlyAllowsExactBoundedCanonicalFields() {
        val s = good.decodeToString()
        for (bad in listOf("", s.dropLast(1), s + "x", "\uFEFF$s", s.replace("manifest_b64", "manifest_\\u006264"),
            s.replace("manifest_b64", "signature_b64"), s.replace("payload_b64", "other"),
            s.replace("==",""), s.replace("DQ==","DR=="), s.replace("DQ==","Dg=="), s.replace("eyJi","eYJi"),
            s.replace("eyJ2", "fCJ2"), s.replace("==","A="), " ".repeat(StatusBannerV2.MAX_ENVELOPE) + s)) {
            reject(bad.toByteArray())
        }
        reject(BannerFixture.envelope(domain = "MIKA-RESOURCE-MANIFEST-V2"))
        reject(BannerFixture.envelope(payload = ByteArray(48 * 1024 + 1)))
        reject(BannerFixture.envelope { it + " ".repeat(16 * 1024) })
        val spaced = verifier.verify(BannerFixture.envelope { " $it\n" })
        assertEquals(verifier.verify(good).text, spaced.text)
        assertNotEquals(verifier.verify(good).manifestHash, spaced.manifestHash)
    }

    @Test fun signedMalformedManifestIsNotTrustedMerelyBecauseItVerifies() {
        for ((from, to) in listOf(
            "\"version\":2" to "\"version\":1", "status-banner" to "config", "mika.dev" to "mika",
            "\"dev\"" to "\"release\"", "fixture-only-1" to "BuIlTiN", "fixture-only-1" to "../foo",
            BannerFixture.ID to BannerFixture.ID.uppercase(),
            "\"sequence\":41" to "\"sequence\":041", "\"sequence\":41" to "\"sequence\":4.1e1",
            "\"sequence\":41" to "\"sequence\":\"41\"", "\"sequence\":41" to "\"sequence\":-41",
            "\"sequence\":41" to "\"sequence\":9007199254740992", "1797203600" to "1797286401",
            "1797203600" to "1797200000", "\"payload_size\":33" to "\"payload_size\":34",
            "\"max_version_code\":94" to "\"max_version_code\":2147483648",
            "\"channel\":" to "\"\\u0063hannel\":\"dev\",\"channel\":",
            "\"channel\":" to "\"unknown\":0,\"channel\":",
        )) {
            reject(BannerFixture.envelope { it.replace(from, to) })
        }
        reject(BannerFixture.envelope { "\uFEFF$it" })
        reject(BannerFixture.envelope { it + "[]" })
    }

    @Test fun signedPayloadIsOneBoundedPlainTextField() {
        fun withText(text: String) = BannerFixture.envelope(payload = """{"bannerText":"$text"}""".toByteArray())
        for (bad in listOf("", " ", " leading", "trailing\u00a0", "a\u0085b", "a\u2028b",
            "a\u2029b", "a\u202eb", "a\\u001fb", "a\\uD800b", "\\uDC00", "🍀".repeat(81),
            "a\",\"bannerText\":\"b", "a\",\"action\":\"open")) reject(withText(bad))
        reject(BannerFixture.envelope(payload = byteArrayOf(0xc3.toByte(), 0x28)))
        assertEquals("🍀".repeat(80), verifier.verify(withText("🍀".repeat(80))).text)
        assertEquals("🍀", verifier.verify(withText("\\ud83c\\udf40")).text)
    }
}
