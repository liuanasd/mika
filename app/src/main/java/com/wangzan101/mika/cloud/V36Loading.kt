package com.wangzan101.mika.cloud

import java.text.Normalizer

/** Local signal only. No candidate label, recognized string or location is retained here. */
internal object V36Loading {
    const val MAX_RESAMPLES = 2
    const val WAIT_MS = 4_000L
    enum class Reason { EMPTY, PROGRESS }

    private val percent = Regex("""(?:[0-9]{1,2}(?:[.,][0-9]{1,2})?|100(?:[.,]0{1,2})?)%""")
    private val progress = Regex(
        """(?i)(?:loading|正在加载|加载中|载入中|正在载入|正在更新|正在初始化|初始化中|connecting|正在连接)[.:…·]*(?:\(?""" +
            percent.pattern + """\)?)?[.…·]*"""
    )

    fun isProgress(value: String): Boolean {
        if (value.isBlank() || value.length > 48) return false
        val text = Normalizer.normalize(value, Normalizer.Form.NFKC).filterNot(Char::isWhitespace)
        return percent.matches(text) || progress.matches(text)
    }

    /** Only fresh planning or post-action observation invokes this, never an action rebind.
     * An unknown security/overlay/capture error is NOT evidence of a loading page. */
    fun reason(status: String, nativeAction: Boolean, progressHint: Boolean,
               blankOrNoAnchor: Boolean): Reason? = when {
        nativeAction -> null
        status == "OCR_EMPTY" -> if (progressHint) Reason.PROGRESS else Reason.EMPTY
        status == "CAPTURE_UNCERTAIN" && blankOrNoAnchor -> Reason.EMPTY
        status != "OK" -> null
        progressHint -> Reason.PROGRESS
        else -> null
    }

    fun nextAttempt(previous: Int, reason: Reason?, observationCurrent: Boolean): Int? =
        if (reason != null && observationCurrent && previous in 0 until MAX_RESAMPLES) previous + 1 else null
}
