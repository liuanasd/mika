package com.wangzan101.mika.hotupdate

import android.content.Context
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.hotupdate.Ed25519Verifier
import com.wangzan101.mika.core.hotupdate.HotUpdateSlotManager
import java.io.File

/**
 * APK-pinned Ed25519 public key for Layer-A (skills/plugins/config) hot-update manifest verification.
 * Only manifests signed with the matching offline release private key will ever be staged or activated.
 * Private keys are NEVER stored in the repository or APK.
 */
object HotUpdateKeys {
    /**
     * Pinned Ed25519 public key (X.509 SPKI Base64 or raw 32-byte Base64).
     * Replace with your release signing Ed25519 public key before shipping production builds.
     */
    const val PINNED_ED25519_PUBLIC_KEY_B64 = "MCowBQYDK2VwAyEAuV3yR0dE2tQ9jG8n4k5vF1xH2pL7cW9zA3mB6qN8eKs="

    fun pinnedPublicKey(): ByteArray = Ed25519Verifier.publicKeyFromBase64(PINNED_ED25519_PUBLIC_KEY_B64)

    fun createManager(context: Context): HotUpdateSlotManager {
        val app = context.applicationContext as? MikaApp
        return HotUpdateSlotManager(
            rootDir = File(context.applicationContext.filesDir, "hotupdate"),
            pinnedPublicKey = pinnedPublicKey(),
            onRollback = { releaseId, reason ->
                app?.telemetry?.reportRollback(releaseId, reason)
            },
        )
    }
}
