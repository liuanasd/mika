package com.wangzan101.mika

import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import com.wangzan101.mika.core.learn.memory.SensitiveFilter
import java.text.Normalizer

/**
 * Local floor for the two side-by-side Dev variants (including non-debuggable
 * perf). No preference, restored profile, model reply or remote setting is a
 * release for this fence. A task grant is never a grant to handle an OTP.
 */
internal object DevPrivacyFence {
    val enabled: Boolean = BuildConfig.APPLICATION_ID.endsWith(".dev")

    private val privatePackage = Regex(
        """(?:^|[._])(?:mms|messaging|bank\w*|wallet|alipay\w*|authenticator\w*|pay|crypto\w*|password\w*|keychain|credentials?)(?:$|[._])""",
        RegexOption.IGNORE_CASE,
    )
    private val privateSurface = Regex(
        """密码|密碼|口令|验证码|驗證碼|校验码|动态码|安全码|密钥|私钥|助记词|身份核验|身份验证|人脸识别|短信登录|账号登录|账户安全|支付|付款|转账|转帐|汇款|银行卡|信用卡|交易密码|证券交易|借贷|贷款|数字钱包|提现|密码管理|password|passcode|passwd|credential|(?:^|[^a-z])(?:pin|otp|cvv|cvc|2fa|mfa)(?:$|[^a-z])|onetimecode|authorizationcode|securitycode|verificationcode|privatekey|seedphrase|payment|creditcard|bankcard|banktransfer|sendmoney|checkout""",
        RegexOption.IGNORE_CASE,
    )
    private val otpContext = Regex(
        """验证码|驗證碼|校验码|动态码|安全码|短信码|取件码|口令|(?:^|[^a-z])(?:otp|pin|cvv|cvc|2fa|mfa|passcode)(?:$|[^a-z])|verificationcode|securitycode|onetimecode|authorizationcode|authcode""",
        RegexOption.IGNORE_CASE,
    )
    private val opaqueCode = Regex("""^\d{4,8}$""")

    fun privateApp(pkg: String?) = enabled && (pkg.isNullOrBlank() || privatePackage.containsMatchIn(pkg))

    internal fun isOtpContext(value: CharSequence?): Boolean {
        if (value.isNullOrBlank()) return false
        val text = Normalizer.normalize(value, Normalizer.Form.NFKC)
            .filterNot { it.isWhitespace() || it.category == CharCategory.FORMAT }
        return otpContext.containsMatchIn(text)
    }

    internal fun isSensitiveText(value: CharSequence?): Boolean {
        if (value.isNullOrBlank()) return false
        val text = Normalizer.normalize(value, Normalizer.Form.NFKC)
            .filterNot { it.isWhitespace() || it.category == CharCategory.FORMAT }
        return privateSurface.containsMatchIn(text) || SensitiveFilter.hit(text) != null
    }

    fun sensitive(value: CharSequence?): Boolean = enabled && isSensitiveText(value)

    internal fun isOtpNode(node: AccessibilityNodeInfo): Boolean =
        isOtpContext(node.viewIdResourceName) || isOtpContext(node.hintText) ||
            isOtpContext(node.contentDescription) || isOtpContext(node.paneTitle)

    fun protectedNode(node: AccessibilityNodeInfo): Boolean {
        if (!enabled) return false
        if (node.isPassword || privateApp(node.packageName?.toString())) return true
        val type = node.inputType
        val variation = type and InputType.TYPE_MASK_VARIATION
        when (type and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT -> if (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD) return true
            InputType.TYPE_CLASS_NUMBER -> if (variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD) return true
        }
        return sensitive(node.viewIdResourceName) || sensitive(node.hintText) ||
            sensitive(node.contentDescription) || sensitive(node.paneTitle) || sensitive(node.text)
    }

    internal fun isUnsafeInputText(text: String, targetContext: CharSequence? = null): Boolean {
        if (isSensitiveText(text)) return true
        val digits = text.filterNot { it.isWhitespace() || it == '-' }
        return opaqueCode.matches(digits) && isOtpContext(targetContext)
    }

    fun unsafeInput(text: String): Boolean = enabled && isUnsafeInputText(text)

    fun unsafeInput(text: String, node: AccessibilityNodeInfo?): Boolean {
        if (!enabled) return false
        if (isSensitiveText(text)) return true
        if (node == null) return false
        val digits = text.filterNot { it.isWhitespace() || it == '-' }
        return opaqueCode.matches(digits) && isOtpNode(node)
    }

    // Inbox mutations also read the old row back. Clipboard writes return
    // their previous contents. Both can disclose a code before redaction.
    fun deniesPhoneData(kind: String): Boolean = enabled && (
        (kind.startsWith("sms") && kind != "sms_send") ||
            kind == "clipboard" || kind == "notifications"
        )
}
