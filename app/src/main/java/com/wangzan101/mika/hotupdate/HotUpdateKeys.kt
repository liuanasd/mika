package com.wangzan101.mika.hotupdate

import android.content.Context
import com.wangzan101.mika.core.hotupdate.Ed25519Pure
import com.wangzan101.mika.core.hotupdate.Ed25519Verifier
import com.wangzan101.mika.core.hotupdate.HotUpdateSlotManager
import java.io.File

/**
 * APK-pinned Ed25519 public key for Layer-A (skills/plugins/config) hot-update manifest verification.
 * The historical example below is NOT a usable release pin. Leave resource updates off until
 * an independently approved release public key is supplied in a reviewed build.
 * Private keys are NEVER stored in the repository or APK.
 */
object HotUpdateKeys {
    /**
     * Pinned Ed25519 public key (X.509 SPKI Base64 or raw 32-byte Base64).
     * Replace with your release signing Ed25519 public key before shipping production builds.
     */
    const val PINNED_ED25519_PUBLIC_KEY_B64 = "MCowBQYDK2VwAyEAuV3yR0dE2tQ9jG8n4k5vF1xH2pL7cW9zA3mB6qN8eKs="

    /** No generated key, runtime key injection or APK-certificate fallback. */
    fun pinnedPublicKey(): ByteArray? = runCatching {
        Ed25519Verifier.publicKeyFromBase64(PINNED_ED25519_PUBLIC_KEY_B64)
            .takeIf(Ed25519Pure::isValidPublicKey)
    }.getOrNull()

    fun createManager(context: Context, onRollback: (String, String) -> Unit): HotUpdateSlotManager? {
        val key = pinnedPublicKey() ?: return null
        return HotUpdateSlotManager(
            rootDir = File(context.applicationContext.filesDir, "hotupdate"),
            pinnedPublicKey = key,
            onRollback = onRollback,
        )
    }
}

/** v4.4 C12-1: a higher versionCode is upgradeable even when versionName is identical
 *  (e.g. dev 0.6.4 VC85 over VC84); never block OTA on a versionName string match. */
internal fun isNewerOtaVersion(localVersionCode: Int, remoteVersionCode: Int): Boolean =
    remoteVersionCode > localVersionCode
