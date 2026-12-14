package com.wangzan101.mika

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DevPrivacyFenceTest {

    @Test
    fun longNormalPageTextIsNotFlaggedAsSensitive() {
        val jd = buildString {
            repeat(120) {
                append("岗位职责：负责 Android 客户端与 Go 后端性能优化、自动化测试和系统稳定性建设。")
            }
        }
        assertTrue(jd.length > 2_048)
        assertFalse(DevPrivacyFence.isSensitiveText(jd))
        assertFalse(DevPrivacyFence.isUnsafeInputText(jd))
    }

    @Test
    fun longTextContainingRealSecretIsStillBlocked() {
        val withOtp = "职位说明 ".repeat(500) + " 验证码: 482910"
        assertTrue(withOtp.length > 2_048)
        assertTrue(DevPrivacyFence.isSensitiveText(withOtp))
        assertTrue(DevPrivacyFence.isUnsafeInputText(withOtp))
    }

    @Test
    fun ordinaryNumbersAreAllowedWhileOtpContextBlocksFourToEightDigits() {
        assertFalse(DevPrivacyFence.isUnsafeInputText("15000"))
        assertFalse(DevPrivacyFence.isUnsafeInputText("2026"))
        assertFalse(DevPrivacyFence.isUnsafeInputText("100000", "搜索薪资范围"))
        assertFalse(DevPrivacyFence.isUnsafeInputText("123456", "edit_salary_input"))

        assertTrue(DevPrivacyFence.isUnsafeInputText("482910", "请输入短信验证码"))
        assertTrue(DevPrivacyFence.isUnsafeInputText("482910", "com.example:id/otp_code_input"))
        assertTrue(DevPrivacyFence.isUnsafeInputText("1234", "请输入PIN码"))
        assertTrue(DevPrivacyFence.isUnsafeInputText("验证码 482910"))
        assertTrue(DevPrivacyFence.isUnsafeInputText("password123"))
    }
}
