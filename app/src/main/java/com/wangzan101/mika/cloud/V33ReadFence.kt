package com.wangzan101.mika.cloud

/** Local, single-use authority to *discard* a raced visual observation and read
 * again. Holds no action, screenshot, coordinates, raw title or task data. */
internal class V33ReadFence(
    private val identity: Any?, private val connection: Any?, private val epoch: Long?,
    private val policy: Long, private val titleDigest: String?,
) {
    private var used = false

    fun matches(identity: Any?, connection: Any?, epoch: Long?, policy: Long, titleDigest: String?) =
        identity != null && identity === this.identity && connection != null && connection === this.connection &&
            epoch != null && epoch == this.epoch && policy == this.policy &&
            titleDigest != null && titleDigest == this.titleDigest

    fun retry(detail: CaptureDetail?, unissuedPlanningRead: Boolean, generationChanged: Boolean): Boolean {
        if (used || detail != CaptureDetail.GENERATION_CHANGED || !unissuedPlanningRead || !generationChanged)
            return false
        used = true
        return true
    }
}
