package com.wangzan101.mika.cloud

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * v4.4 C02-2: the install identity used for zero-invite registration.
 *
 * A P-256 key lives in AndroidKeyStore, so the private half never reaches app
 * storage and survives process death but not a wipe. Registration proves
 * possession by signing the relay's single-use nonce; the server binds the exact
 * SPKI bytes to this device. Rotating the key is equivalent to a new install.
 */
internal class DeviceIdentity(private val alias: String = "mika-device-identity") {

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    /** SPKI DER of the install key; generates the pair on first use. */
    fun publicKey(): ByteArray {
        ensurePair()
        return requireNotNull(keyStore().getCertificate(alias)?.publicKey?.encoded) { "device key missing" }
    }

    fun sign(payload: ByteArray): ByteArray {
        ensurePair()
        val key = keyStore().getKey(alias, null) as? PrivateKey ?: error("device key missing")
        return Signature.getInstance("SHA256withECDSA").run {
            initSign(key)
            update(payload)
            sign()
        }
    }

    private fun ensurePair() {
        val store = keyStore()
        if (store.containsAlias(alias)) return
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
            initialize(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build(),
            )
            generateKeyPair()
        }
    }
}
