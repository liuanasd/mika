package com.wangzan101.mika.cloud

import com.wangzan101.mika.core.cloud.CloudApi

/** User input is submitted as an intent, never as a guessed workflow id. */
internal fun intentSubmissionReady(draft: String, remaining: Int, accessible: Boolean, busy: Boolean, mandatoryUpgrade: Boolean) =
    CloudApi.validIntent(draft) && remaining > 0 && accessible && !busy && !mandatoryUpgrade

/** Existing explicit-dispatch shape remains available to old integrations; not a user-facing picker. */
internal const val CLOUD_INPUT_LIMIT = 500 // historical explicit client integrations
internal fun cloudSubmissionReady(id: String?, catalog: List<String>, draft: String, remaining: Int,
    accessible: Boolean, busy: Boolean, mandatoryUpgrade: Boolean): Boolean =
    !id.isNullOrBlank() && id in catalog && draft.length <= CLOUD_INPUT_LIMIT && remaining > 0 &&
        accessible && !busy && !mandatoryUpgrade
