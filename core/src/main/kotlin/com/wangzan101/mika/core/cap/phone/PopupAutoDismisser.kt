package com.wangzan101.mika.core.cap.phone

import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement

/**
 * 本地干扰弹窗免疫器（Auto-Dismiss Popup Guard）：
 * 在动作感知阶段以 <5ms 耗时本地识别国内常见非敏感干扰弹窗（开屏广告、版本升级提示、好评引导、青少年模式提醒、领券遮罩），
 * 无需浪费一次大模型往返即可安全点掉。
 *
 * 严格安全护栏：
 * - 遇到受保护/密码界面直接跳过；
 * - 任何含敏感词（支付/付款/转账/授权/允许/同意/删除/卸载/登录/绑定）的按钮或上下文绝不误触。
 */
object PopupAutoDismisser {

    data class DismissCandidate(
        val ref: String,
        val label: String,
        val reason: String,
    )

    private val SENSITIVE_BUTTON_WORDS = listOf(
        "支付", "付款", "转账", "立即购买", "确认订单", "授权", "允许", "同意", "接受",
        "删除", "卸载", "注销", "清空", "登录", "绑定", "实名", "确定", "确认", "继续",
    )

    private val SENSITIVE_SCREEN_WORDS = listOf(
        "输入密码", "支付密码", "指纹验证", "人脸验证", "确认付款", "是否允许", "申请获取",
        "隐私政策", "用户协议", "权限申请", "删除确认", "注销账号",
    )

    private val AD_SKIP_EXACT = setOf("跳过", "跳过广告", "关闭广告", "跳过开屏", "跳过此广告")
    private val AD_SKIP_REGEX = Regex("^跳过\\s*[0-9]{0,2}\\s*[sS秒]?$")

    private val UPDATE_DISMISS = setOf("暂不更新", "以后再说", "稍后提醒", "忽略此版本", "下次再说", "暂不升级", "稍后再说")
    private val PROMO_DISMISS = setOf("残忍拒绝", "关闭弹窗", "暂不开启", "不了，谢谢", "下次吧", "暂不评价", "残忍离开")
    private val TEEN_MODE_CONTEXT = listOf("青少年模式", "未成年人模式", "儿童模式")
    private val TEEN_MODE_DISMISS = setOf("我知道了", "知道了", "暂不开启")

    fun findCandidate(snapshot: ScreenSnapshot): DismissCandidate? {
        if (snapshot.protected || snapshot.elements.isEmpty()) return null
        val allText = snapshot.elements.joinToString(" ") { it.name.trim() }
        if (SENSITIVE_SCREEN_WORDS.any { it in allText }) return null

        val isTeenPopup = TEEN_MODE_CONTEXT.any { it in allText }
        val clickable = snapshot.elements.filter { it.clickable && !it.editable }

        for (el in clickable) {
            val label = el.name.trim()
            if (label.isEmpty() || label.length > 16) continue
            if (isSensitiveLabel(label)) continue

            if (label in AD_SKIP_EXACT || AD_SKIP_REGEX.matches(label)) {
                return DismissCandidate(el.ref, label, "ad_skip")
            }
            if (label in UPDATE_DISMISS) {
                return DismissCandidate(el.ref, label, "update_nag")
            }
            if (label in PROMO_DISMISS) {
                return DismissCandidate(el.ref, label, "promo_or_rating")
            }
            if (isTeenPopup && label in TEEN_MODE_DISMISS) {
                return DismissCandidate(el.ref, label, "teen_mode_notice")
            }
        }
        return null
    }

    private fun isSensitiveLabel(label: String): Boolean =
        SENSITIVE_BUTTON_WORDS.any { it in label }
}
