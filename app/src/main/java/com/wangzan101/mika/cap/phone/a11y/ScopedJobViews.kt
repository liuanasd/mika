package com.wangzan101.mika.cap.phone.a11y

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo as Node
import com.wangzan101.mika.core.cloud.CloudTelemetry
import com.wangzan101.mika.core.cloud.GeneralExploreBoundary as Boundary
import java.security.MessageDigest
import java.util.Locale

/**
 * Device-side ceiling for the ONE audited third-party package/build. The relay grant may only
 * narrow it. Changes to the app, its signer or the audited native tree fail closed.
 * Screen labels can tighten the guard, never grant a click. No editable control or surrogate
 * coordinate is used. Free-form titles, chat history and contact/account names stay on-device.
 */
internal class ScopedJobViews(private val context: Context) {
    companion object { const val VERSION = 1421010L }

    @Suppress("DEPRECATION")
    fun installed(): Boolean = runCatching {
        if (Build.VERSION.SDK_INT < 28) return false
        val info = context.packageManager.getPackageInfo(Boundary.JOBS, PackageManager.GET_SIGNING_CERTIFICATES)
        val signer = info.signingInfo?.apkContentsSigners?.singleOrNull() ?: return false
        info.longVersionCode == VERSION &&
            MessageDigest.getInstance("SHA-256").digest(signer.toByteArray()).joinToString("") {
                "%02x".format(Locale.ROOT, it.toInt() and 255)
            } == Boundary.JOBS_SIGNER
    }.getOrDefault(false)

    private val prefix = Boundary.JOBS + ":id/"
    private fun Node.id(suffix: String) = viewIdResourceName == prefix + suffix
    private fun Node.native() = packageName?.toString() == Boundary.JOBS && isEnabled && isVisibleToUser &&
        !isPassword && !isCheckable && !isEditable && className?.toString()?.contains("WebView", true) != true
    private val categories = mapOf("立即沟通" to "send_message", "继续沟通" to "send_message", "发送消息" to "send_message",
        "发送" to "send_message", "发消息" to "send_message", "发简历" to "send_resume",
        "投递简历" to "send_resume", "同意发送简历" to "send_resume", "发送简历" to "send_resume",
        "立即投递" to "send_resume", "投递" to "send_resume", "感兴趣" to "send_resume",
        "确认付款" to "payment", "立即支付" to "payment", "确认删除" to "delete", "删除" to "delete", "提交" to "submit")
    private fun category(n: Node): String? {
        if (!n.native() || !n.isClickable || n.viewIdResourceName?.let { it.startsWith(prefix) && CloudTelemetry.isResource(it) } != true) return null
        val captions = listOf(n.text, n.contentDescription).mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }
        val byCaption = captions.mapNotNull(categories::get).toSet()
        // Multiple competing semantics ⇒ withhold this control rather than publish a false receipt.
        if (byCaption.size > 1) return null
        val cat = byCaption.singleOrNull()
        if (n.id("btn_chat") || n.id("btnToChat")) return if (cat == null || cat == "send_message") "send_message" else null
        return cat // Deny/hold only; never a source of navigation rights.
    }
    data class Target(val category: String?, val role: String, val label: String, val navigation: Boolean)
    fun describe(n: Node): Target? {
        val cat = category(n)
        if (cat != null) return Target(cat, "button", when (cat) {
            "send_resume" -> "发送简历"; "send_message" -> "沟通"; "payment" -> "支付"; "delete" -> "删除"; else -> "提交"
        }, false)
        val row = jobRow(n) ?: return null
        if (!row.native()) return null
        val s = n.text?.toString()?.take(128).orEmpty()
        val cpp = s.contains("C++", true) || s.contains("C＋＋", true)
        val intern = s.contains("实习") || s.contains("intern", true)
        return Target(null, "row", "查看职位详情" + (if (cpp) " · C++" else "") + (if (intern) " · 实习" else ""), true)
    }
    /** Resolve only the exact list item's native click from a vetted title. Not a generic
     * nearest-clickable-parent search. The click is never forwarded to any child (e.g. CTA).
     */
    fun jobRow(n: Node): Node? {
        if (!n.native() || !n.id("tv_position_name") || n.isLongClickable || n.isClickable ||
            n.text.isNullOrBlank() || n.childCount != 0) return null
        var p = n
        for (part in listOf("cl_position", "view_job_card", "boss_job_card_view", "cl_card_container")) {
            val parent = p.parent ?: return null
            if (!parent.native() || parent.windowId != n.windowId || !parent.id(part) || parent.isClickable || parent.isLongClickable) return null
            p = parent
        }
        val row = p.parent ?: return null
        if (!row.native() || row.windowId != n.windowId || !row.viewIdResourceName.isNullOrBlank() ||
            row.className?.toString() != "android.widget.LinearLayout" || !row.isClickable || row.isLongClickable) return null
        val list = row.parent ?: return null
        if (!list.native() || !list.id("rv_list") || list.windowId != n.windowId ||
            list.className?.toString()?.endsWith("RecyclerView") != true) return null
        if (row.findAccessibilityNodeInfosByViewId(prefix + "tv_position_name").filter { it.isVisibleToUser }.singleOrNull() != n) return null
        return row
    }
}
