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

/** v4.4 C12-1: a higher versionCode is upgradeable even when versionName is identical
 *  (e.g. dev 0.6.4 VC85 over VC84); never block OTA on a versionName string match. */
internal fun isNewerOtaVersion(localVersionCode: Int, remoteVersionCode: Int): Boolean =
    remoteVersionCode > localVersionCode

/** v4.4 C12-1: A/B hot-update slot. Download writes the inactive slot; only a verified
 *  SHA256 atomically commits the switch; a failed boot self-check rolls back to the old slot. */
internal class ABSlotManager(initialSlot: String = "A") {
    var activeSlot: String = initialSlot; private set
    val inactiveSlot: String get() = if (activeSlot == "A") "B" else "A"

    fun commitInactiveSlot(expectedSha256: String, actualSha256: String): Boolean {
        if (expectedSha256.length != 64 || expectedSha256 != actualSha256) return false
        activeSlot = inactiveSlot
        return true
    }

    fun rollbackSlot() {
        activeSlot = inactiveSlot
    }
}
