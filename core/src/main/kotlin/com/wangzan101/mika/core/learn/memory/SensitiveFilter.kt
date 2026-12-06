package com.wangzan101.mika.core.learn.memory

import com.wangzan101.mika.core.run.record.Redactor
import java.text.Normalizer
import java.time.DateTimeException
import java.time.LocalDate

/**
 * 记忆与技能草稿的敏感信息关卡:命中就不存。
 * 手机号、地址、生日、家人称呼不在此列——它们是办事常用的事实。
 */
object SensitiveFilter {
    private const val KEYWORDS =
        "支付密码|密码|口令|验证码|校验码|动态码|安全码|安全问题|" +
            "(?<![A-Za-z])(?:password|passcode|passwd|cvv|cvc|verification code|security code|security question|one-time code)(?![A-Za-z])"
    // 这两个词太短,常见于普通英文(pinned、hotpot),只在后面跟数字时才算
    private const val DIGIT_KEYWORDS = "(?<![A-Za-z])(?:pin|otp)(?![A-Za-z])"
    private const val GAP = "[\\s:：=,，是为叫]{0,4}(?:(?:is|was|are)\\s+)?"
    private const val OWNER = "\\s*(?:就是|是|为)(?:我的|我|用户的)?\\s*"

    // 关键词与 4 位以上数字/字母串之间只允许很短的连接(「是」「:」「 is 」),免得一句普通话里的数字被误判
    private val KEYWORD_RULES = listOf(
        Regex("(?:$KEYWORDS)$GAP[A-Za-z0-9]{4,}", RegexOption.IGNORE_CASE),
        Regex("(?<![A-Za-z0-9])[A-Za-z0-9]{4,}$OWNER(?:$KEYWORDS)", RegexOption.IGNORE_CASE),
        Regex("$DIGIT_KEYWORDS$GAP[0-9]{4,}", RegexOption.IGNORE_CASE),
        Regex("(?<![A-Za-z0-9])[0-9]{4,}$OWNER$DIGIT_KEYWORDS", RegexOption.IGNORE_CASE),
    )
    private val ID_NUMBER = Regex("(?<![0-9])[1-9][0-9]{16}[0-9Xx](?![0-9A-Za-z])")
    // 数字之间允许单个空格或连字符(卡号常分组书写)
    private val CARD_LIKE = Regex("(?<![0-9])[0-9](?:[ -]?[0-9]){12,18}(?![0-9])")
    private val PORTRAIT_PHONE_CN = Regex("(?<!\\d)(?:\\+?86[-\\s]?)?1[3-9]\\d(?:[-\\s]?\\d{4}){2}(?!\\d)")
    private val PORTRAIT_PHONE_CONTEXT = Regex("(?:手机|电话|联系方式|tel|phone|mobile)\\s*[:：=]?\\s*\\+?\\d[\\d\\s\\-]{6,14}\\d", RegexOption.IGNORE_CASE)
    private val PORTRAIT_SECRET_KV = Regex("(?:api[-_\\s]?key|secret[-_\\s]?key|access[-_\\s]?token|private[-_\\s]?key|auth[-_\\s]?token)\\s*[:：=]\\s*[A-Za-z0-9._\\-]{8,}", RegexOption.IGNORE_CASE)
    private val PORTRAIT_OTP_CONTEXT = Regex("(?:验证码|动态码|校验码|取件码|安全码|口令|otp|passcode)\\s*[:：=]?\\s*[A-Za-z0-9]{4,10}", RegexOption.IGNORE_CASE)
    private val PORTRAIT_CARD_CONTEXT = Regex("(?:银行卡|信用卡|借记卡|卡号|bank\\s*card|card\\s*no)\\s*[:：=]?\\s*\\d(?:[ -]?\\d){11,18}", RegexOption.IGNORE_CASE)
    private val SPACES = Regex("\\s+")
    private val ID_WEIGHTS = intArrayOf(7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2)
    private const val ID_CHECK = "10X98765432"

    /** 命中的类别名(`api_key`|`id_number`|`card_number`|`password`);未命中 null。 */
    fun hit(text: String): String? {
        // 全角数字字母、兼容字符先统一;关键词规则再对去掉空白的文本查一遍(「验证码 1 2 3 4」)
        val t = Normalizer.normalize(text, Normalizer.Form.NFKC)
        val compact = SPACES.replace(t, "")
        return when {
            Redactor.text(t) != t -> "api_key"
            ID_NUMBER.findAll(t).any { validId(it.value) } -> "id_number"
            CARD_LIKE.findAll(t).any { luhn(it.value.filter(Char::isDigit)) } -> "card_number"
            KEYWORD_RULES.any { it.containsMatchIn(t) || it.containsMatchIn(compact) } -> "password"
            else -> null
        }
    }

    /**
     * 端侧用户肖像记忆专用硬拦截：在 [hit]（密码/验证码/身份证/Luhn银行卡/API Key）基础上，
     * 追加拦截手机号与明文密钥/验证码/卡号上下文，任何命中均严禁写入持久化文件或肖像。
     */
    fun hitPortrait(text: String): String? {
        val base = hit(text)
        if (base != null) return base
        val t = Normalizer.normalize(text, Normalizer.Form.NFKC)
        val compact = SPACES.replace(t, "")
        return when {
            PORTRAIT_SECRET_KV.containsMatchIn(t) -> "api_key"
            PORTRAIT_PHONE_CN.containsMatchIn(t) || PORTRAIT_PHONE_CN.containsMatchIn(compact) -> "phone_number"
            PORTRAIT_PHONE_CONTEXT.containsMatchIn(t) -> "phone_number"
            PORTRAIT_OTP_CONTEXT.containsMatchIn(t) || PORTRAIT_OTP_CONTEXT.containsMatchIn(compact) -> "password"
            PORTRAIT_CARD_CONTEXT.containsMatchIn(t) || PORTRAIT_CARD_CONTEXT.containsMatchIn(compact) -> "card_number"
            else -> null
        }
    }

    /** 送入轻量模型提炼肖像前的预脱敏，先把明文密钥与手机号替换为脱敏占位，双重防泄漏。 */
    fun sanitizeForPortraitPrompt(text: String): String {
        val t = Normalizer.normalize(text, Normalizer.Form.NFKC)
        var out = Redactor.text(t)
        out = PORTRAIT_PHONE_CN.replace(out, "[REDACTED_PHONE]")
        out = PORTRAIT_SECRET_KV.replace(out, "[REDACTED_KEY]")
        out = PORTRAIT_OTP_CONTEXT.replace(out, "[REDACTED_CODE]")
        out = PORTRAIT_CARD_CONTEXT.replace(out, "[REDACTED_CARD]")
        return out
    }

    /** 出生日期段是真实日期,末位符合 ISO 7064 MOD 11-2。 */
    private fun validId(id: String): Boolean {
        val birth = try {
            LocalDate.of(id.substring(6, 10).toInt(), id.substring(10, 12).toInt(), id.substring(12, 14).toInt())
        } catch (e: DateTimeException) {
            return false
        }
        if (birth.year < 1900) return false
        val sum = (0 until 17).sumOf { (id[it] - '0') * ID_WEIGHTS[it] }
        return ID_CHECK[sum % 11] == id[17].uppercaseChar()
    }

    private fun luhn(digits: String): Boolean {
        if (digits.length !in 13..19) return false
        var sum = 0
        digits.reversed().forEachIndexed { i, c ->
            var d = c - '0'
            if (i % 2 == 1) { d *= 2; if (d > 9) d -= 9 }
            sum += d
        }
        return sum % 10 == 0
    }
}
