package com.wangzan101.mika.about

import org.junit.Assert.*
import org.junit.Test

class ApkReleaseIdentityTest {
    private val release = ReleaseInfo("0.6.4", "Mika", "", null,
        "https://github.com/liuanasd/mika/releases/tag/v0.6.4",
        "https://github.com/liuanasd/mika/releases/download/v0.6.4/Mika-v0.6.4.apk",
        apkSize = 1234L, apkDigest = "sha256:" + "a".repeat(64))

    @Test fun incompleteMetadataCannotStartDownload() {
        for (bad in listOf(release.copy(apkUrl = null), release.copy(apkSize = null),
            release.copy(apkSize = 0L), release.copy(apkDigest = null),
            release.copy(apkDigest = "sha256:invalid"), release.copy(betaVersionCode = 0L))) {
            assertFalse(ApkIntegrity.hasCompleteMetadata(bad))
            assertNull(ApkIntegrity.releaseKey(bad))
            try {
                ApkIntegrity.requireCompleteMetadata(bad)
                fail("Incomplete metadata was accepted")
            } catch (e: ApkRejected) {
                assertEquals(ApkRejected.Reason.Corrupt, e.reason)
            }
        }
    }

    @Test fun sameUrlWithDifferentBytesHasDifferentIdentity() {
        val key = ApkIntegrity.releaseKey(release)
        assertNotNull(key)
        assertNotEquals(key, ApkIntegrity.releaseKey(release.copy(apkDigest = "sha256:" + "b".repeat(64))))
        assertNotEquals(key, ApkIntegrity.releaseKey(release.copy(apkSize = 1235L)))
        assertNotEquals(key, ApkIntegrity.releaseKey(release.copy(version = "0.6.5")))
        assertNotEquals(key, ApkIntegrity.releaseKey(release.copy(betaVersionCode = 84L)))
        assertEquals(key, ApkIntegrity.releaseKey(release.copy(notes = "Updated notes")))
        assertEquals(key, ApkIntegrity.releaseKey(release.copy(apkDigest = "sha256:" + "A".repeat(64))))
    }
}
