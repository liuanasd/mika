package com.wangzan101.mika.about

import com.wangzan101.mika.BuildConfig
import com.wangzan101.mika.R
import com.wangzan101.mika.i18n.tr
import java.net.URLEncoder

/** Mika 对外的地址都在这里:仅指向专属自维护仓库 liuanasd/mika 与可选的构建注入私有 VPS 更新源，不再检查或拉取上游仓库更新。 */
object MikaLinks {
    const val REPO = "https://github.com/liuanasd/mika"
    const val REPO_LABEL = "github.com/liuanasd/mika"
    const val README = "$REPO#readme"
    const val RELEASES = "$REPO/releases"
    const val NEW_ISSUE = "$REPO/issues/new"
    const val X = REPO
    const val X_HANDLE = "liuanasd/mika"
    /** 检查更新兜底地址：仅请求专属仓库 liuanasd/mika 的 GitHub 发布页。 */
    const val LATEST_RELEASE_API = "https://api.github.com/repos/liuanasd/mika/releases/latest"

    /** 可选的私有 VPS 更新基址（由 local.properties 构建注入，不在公开源码中硬编码 IP）。 */
    val VPS_UPDATE_BASE: String = BuildConfig.VPS_UPDATE_BASE_URL.trim().trimEnd('/')
    val VPS_RELEASES: String? = VPS_UPDATE_BASE.takeIf { it.startsWith("https://", ignoreCase = true) }?.let { "$it/releases" }
    val VPS_LATEST_RELEASE_API: String? = VPS_RELEASES?.let { "$it/latest" }

    /** 反馈时预先填进问题模板的设备与版本信息。 */
    data class Device(
        val manufacturer: String,
        val model: String,
        val androidRelease: String,
        val sdk: Int,
        val versionName: String,
        val build: String,
    )

    /** 预先填好的问题正文:机型、安卓版本、Mika 版本三行,下面留空几段给用户写。 */
    fun issueBody(d: Device): String {
        val model = if (d.model.startsWith(d.manufacturer, ignoreCase = true)) d.model else "${d.manufacturer} ${d.model}"
        return buildString {
            append(tr(R.string.issue_body, model.trim(), d.androidRelease, d.sdk, d.versionName, d.build))
        }
    }

    /** 新建问题的地址,标题留空、正文预先填好;参数按 URL 编码(空格写成 %20)。 */
    fun issueUrl(d: Device): String = "$NEW_ISSUE?title=&body=${encode(issueBody(d))}"

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}
