package com.wangzan101.mika.cloud

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.core.cloud.GeneralExploreBoundary
import com.wangzan101.mika.core.device.access.AppCategory
import com.wangzan101.mika.core.learn.memory.SensitiveFilter
import com.wangzan101.mika.core.safety.gate.IrrevAction
import com.wangzan101.mika.core.safety.gate.IrreversibleDetector
import com.wangzan101.mika.settings.SafetyPreferences
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun newPlanId() = UUID.randomUUID().toString().replace("-", "")
internal fun planHash(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
    .joinToString("") { "%02x".format(it.toInt() and 255) }

internal class PlanHalt(val reason: String, val userMessage: String, val verdict: String = if (reason in setOf("PROTECTED_SCREEN", "STOP_PRIVATE_SURFACE", "PROTECTED_TARGET", "FINANCIAL_ACTION")) "HELD" else "FAILED",
                        // Privacy classification of a protected-surface halt: "S1"/"S2" keep the
                        // whole-task human hold; "OTHER" is a non-credential/non-financial protected
                        // page the engine may leave with BACK and continue. "" = unclassified (hold).
                        val privacy: String = "") : Exception(reason)
internal fun planRequire(ok: Boolean, reason: String, message: String) {
    if (!ok) throw PlanHalt(reason, message)
}

internal data class PlanApp(
    val pkg: String, val label: String, val version: String, val signer: String, val component: ComponentName,
    val systemApp: Boolean = false,
) {
    fun publicInfo() = buildJsonObject {
        put("package_name", pkg)
        put("label", label)
        put("version_code", version)
        put("signing_digest", signer)
        put("is_system", systemApp)
    }

    /** Construct a fresh, pinned launcher Intent. No data, extras, URIs or component names from a model. */
    fun launchIntent() = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        .setComponent(component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

/** Only actual launchable labels and packages on this phone are eligible. The inventory is never sent.
 * Each candidate is re-bound against Android before launching. */
internal object PlanApplications {
    private val packagePattern = Regex("""[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+""")
    private val excluded = Regex("(^|[._])(bank|wallet|alipay|pay|credential|authenticator|keychain|password|crypto|permissioncontroller|packageinstaller|securitycenter|keyguard)", RegexOption.IGNORE_CASE)
    private fun isSystem(info: android.content.pm.ApplicationInfo): Boolean =
        (info.flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or
            android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0

    private fun eligible(app: MikaApp, pkg: String, label: String): Boolean {
        val policy = app.appAccess.current()
        val allowAll = SafetyPreferences.current().allowAllSensitive
        return pkg.length in 3..128 && packagePattern.matches(pkg) && pkg != app.packageName &&
            !pkg.startsWith("com.wangzan101.mika") && (allowAll || !excluded.containsMatchIn(pkg)) &&
            label.length in 1..96 && (allowAll || (PlanPrivacy.safeLabel(label) && !PlanPrivacy.protected(label))) &&
            (allowAll || (policy.denial(pkg) == null && policy.classifications[pkg]?.category != AppCategory.Finance))
    }

    /** Never choose based on a workflow, exact supported task, or a backend-provided app list. */
    fun resolve(app: MikaApp, goal: String): List<PlanApp> {
        val pm = app.packageManager
        val launch = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val available = pm.queryIntentActivities(launch, 0).mapNotNull { result ->
            val info = result.activityInfo ?: return@mapNotNull null
            if (!info.enabled || !info.exported || !info.applicationInfo.enabled) return@mapNotNull null
            val label = result.loadLabel(pm)?.toString()?.trim() ?: return@mapNotNull null
            if (eligible(app, info.packageName, label)) info.packageName to label else null
        }.distinctBy { it.first }.sortedBy { it.second }
        val sentence = folded(goal)
        val named = available.filter { (pkg, name) ->
            val key = folded(name)
            val asciiHead = key.takeWhile { it in 'a'..'z' || it in '0'..'9' }.takeIf { it.length >= 3 }
            val asciiMatch = asciiHead != null && sentence.split(Regex("[^a-z0-9]+")).any { it == asciiHead }
            (key.length >= 2 && sentence.contains(key)) || asciiMatch || goal.contains(pkg)
        }.filter { (_, name) -> !PlanPrivacy.prohibits(goal, name) }
        val strongest = named.filterNot { (_, label) ->
            named.any { (_, larger) -> folded(larger) != folded(label) && folded(larger).contains(folded(label)) }
        }
        val aliased = if (strongest.isEmpty()) AppAliasCache.match(app, goal, available) else emptyList()
        val proposals = (strongest + aliased).distinctBy { it.first }
            .ifEmpty { V2EntryDiscovery.shortlist(pm, goal, available) }
        return proposals.asSequence().filterNot { PlanPrivacy.prohibits(goal, it.first) }
            .mapNotNull { (pkg, label) -> runCatching { bind(app, pkg, label) }.getOrNull() }.take(8).toList()
    }

    /** Sanitized lightweight catalog of installed launchable apps for server-side 3-tier fuzzy matching. */
    fun catalog(app: MikaApp, limit: Int = 80): List<Pair<String, String>> {
        val pm = app.packageManager
        val launch = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(launch, 0).mapNotNull { result ->
            val info = result.activityInfo ?: return@mapNotNull null
            if (!info.enabled || !info.exported || !info.applicationInfo.enabled) return@mapNotNull null
            val label = result.loadLabel(pm)?.toString()?.trim() ?: return@mapNotNull null
            if (eligible(app, info.packageName, label)) info.packageName to label else null
        }.distinctBy { it.first }.sortedBy { it.second }.take(limit.coerceIn(1, 100))
    }

    /** Dynamically verify & bind any eligible installed app selected by Relay without requiring client-side static whitelist. */
    fun bindDynamic(app: MikaApp, pkg: String): PlanApp? = runCatching {
        val pm = app.packageManager
        val launcher = pm.getLaunchIntentForPackage(pkg)?.component ?: return@runCatching null
        if (launcher.packageName != pkg) return@runCatching null
        val activity = pm.getActivityInfo(launcher, 0)
        val label = activity.loadLabel(pm).toString().trim()
            .ifBlank { activity.applicationInfo.loadLabel(pm).toString().trim() }
        if (label.isBlank() || !eligible(app, pkg, label)) return@runCatching null
        bind(app, pkg, label)
    }.getOrNull()

    fun sensitivePackage(app: MikaApp, pkg: String) =
        !SafetyPreferences.current().allowAllSensitive &&
            (excluded.containsMatchIn(pkg) || app.appAccess.current().classifications[pkg]?.category == AppCategory.Finance)

    /** A foreground handoff is evidence, not a new launch capability. Pin Android's identity
     * for this task. Package-name affinity and provider-proposed labels are not authority. */
    fun linked(app: MikaApp, pkg: String, goal: String, prior: PlanApp?,
               source: PlanApp?, entry: String?): PlanApp? {
        val pm = app.packageManager
        val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        val signing = info.signingInfo?.apkContentsSigners?.singleOrNull() ?: return null
        val signer = planHash(signing.toByteArray())
        val ai = info.applicationInfo ?: return null
        val label = ai.loadLabel(pm).toString().trim()
        if (!ai.enabled || !eligible(app, pkg, label) || PlanPrivacy.prohibits(goal, label) ||
            PlanPrivacy.prohibits(goal, pkg)) return null
        val identity = PlanApp(pkg, label, info.longVersionCode.toString(), signer, ComponentName(pkg, ""), isSystem(ai))
        if (prior != null) return identity.takeIf { prior == it }
        val key = folded(label)
        val named = goal.contains(pkg) || (key.length >= 2 && folded(goal).contains(key))
        val delegated = source != null && signer == source.signer &&
            pm.checkSignatures(source.pkg, pkg) == PackageManager.SIGNATURE_MATCH
        val entryMatch = source != null && key.length >= 2 && entry != null &&
            folded(entry).removePrefix("打开").removePrefix("使用").removeSuffix("打开") == key
        if (!delegated && !named && !entryMatch) return null
        // A label-only handoff is not sufficient if another package claims this launcher.
        if (!delegated && !goal.contains(pkg)) {
            val owners = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .filter { folded(it.loadLabel(pm).toString()) == key }.map { it.activityInfo.packageName }.distinct()
            if (owners.singleOrNull() != pkg) return null
        }
        return identity
    }

    fun bind(app: MikaApp, pkg: String, label: String): PlanApp {
        val pm = app.packageManager
        val launcher = pm.getLaunchIntentForPackage(pkg)?.component
        planRequire(launcher != null && launcher.packageName == pkg && eligible(app, pkg, label),
            "APP_UNAVAILABLE", "无法核验目标应用或此应用已被禁用。")
        val activity = pm.getActivityInfo(requireNotNull(launcher), 0)
        val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        val cert = info.signingInfo?.apkContentsSigners?.singleOrNull()
        planRequire(activity.enabled && activity.exported && activity.packageName == pkg && cert != null &&
            activity.applicationInfo.enabled &&
            (activity.loadLabel(pm).toString().trim() == label || activity.applicationInfo.loadLabel(pm).toString().trim() == label),
            "APP_IDENTITY_UNKNOWN", "无法核验应用启动入口、名称或签名。")
        return PlanApp(pkg, label, info.longVersionCode.toString(), planHash(requireNotNull(cert).toByteArray()), requireNotNull(launcher), isSystem(activity.applicationInfo))
    }

    fun folded(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).filterNot { it.isWhitespace() || it.category == CharCategory.FORMAT }
}

/** Vetoes, not a dictionary of allowed user tasks. Neither data-use consent nor a proposal can relax these. */
internal object PlanPrivacy {
    private val privateData = Regex("""密码|口令|验证码|密钥|私钥|助记词|银行卡|信用卡|身份证|身份证号|安全码|交易码|短信码|一次性口令|身份证明|生物认证|安全验证|身份验证|人脸验证|密碼|驗證碼|轉帳|轉賬|匯款|password|passcode|passwd|(?:^|[^a-z])(pin|otp|cvv|cvc|2fa|mfa)(?:$|[^a-z])|verificationcode|credential|apikey|access[_-]?token|privatekey|seedphrase|mnemonic|authenticator|secretkey|captcha|支付|付款|转账|转帐|充值|汇款|下单|结算|钱包|理财|金融|贷款|借贷|银行卡|银行账户|证券|交易资产|加密货币|提现|payment|paynow|checkout|creditcard|banking|bankcard|transfermoney|wallet|crypto|brokerage""", RegexOption.IGNORE_CASE)
    // Match genuine secrets (tokens, PEM headers, bank card / ID numbers, emails, URLs), not ordinary salary ranges like "15000-20000" or dates "2026-12-14".
    private val secrets = Regex("""[\p{Cf}\p{Cs}]|\b[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}|\b\d{16,19}\b|\b\d{17}[\dXx]\b|[A-Za-z0-9_\-]{32,}|://|(?:sk|ghp|bearer)[-_ ][A-Za-z0-9_-]{5,}""", RegexOption.IGNORE_CASE)
    private val privateContext = Regex("""登录密码|登陆密码|隐私密码|钥匙串|登录凭据|授权码|安全中心|安全设置|指纹解锁|面容解锁|authcode|fingerprint|securitycode|imei|serialnumber|android_id""", RegexOption.IGNORE_CASE)
    private val denied = Regex("""(?:严禁|禁止|不允许|不要|不得|不能|不准|不用|不可|不去|不再|别|不|勿|切勿|don['’]?t|donot|never|without|mustnot|forbid)([^，。；！,.!;]{1,45})""", RegexOption.IGNORE_CASE)
    private val outbound = Regex("""发送|发信|发消息|发出|提交|发布|发表|投递|投简历|发简历|沟通|打招呼|分享|转发|应聘|拨打|拨号|呼叫|上传|同意|授予|授权|允许|开通|开会员|订阅|关注|加好友|邀请|确认订单|安装|允许访问|修改权限|解绑|导出|分享链接|开启服务|投稿|评论|回复|send|submit|applynow|upload|share|authorize|grant|accept|install|subscribe|publish|forward|invite|message|dial|callnow|agree|allow""", RegexOption.IGNORE_CASE)
    private val destructive = Regex("""删除|清理|清空|移除|卸载|注销|重置|还原|覆盖|替换|格式化|粉碎|抹掉|永久|恢复出厂|剪切|强行停止|恢复默认|remove|erase|delete|overwrite|replace|uninstall|reset|clearall|wipe|cleanup|destroy|discard|factoryreset""", RegexOption.IGNORE_CASE)
    private val commit = Regex("""^(确认|确定|保存|完成|好|好的|是|提交更改|应用|应用更改|继续|ok|yes|confirm|apply|save|done|continue|finish)$""", RegexOption.IGNORE_CASE)
    private val mutate = Regex("""新建|新增|保存|创建|编辑|添加|写入|粘贴|复制到|移动到|重命名|修改|更改|置顶|收藏|标记|设为|切换|启用|关闭功能|开启|下载到|保存到|create|newfolder|addnote|rename|edit|favorite|movehere|paste|copyto|additem|savetodisk|enable|disable""", RegexOption.IGNORE_CASE)
    private val prohibitEffect = Regex("""不(?:要|得|允许|准|能)?(?:修改|更改|改动|写入|保存|创建|新建|点击开关)|不改动|不写入|不保存|不创建|不新建|不要写|不能修改|只查看|仅查看|只看|只查询|只查|只读|readonly|donotchange|donotmodify""")
    private val negativeContact = Regex("""外发|发送|发出|投递|沟通|联系|回复|简历|消息|应聘|提交|send|submit|message|apply|contact|resume|^(?:发|投)$""")
    private val record = Regex("""(?:已(?:发送|投递|发布|提交|回复|申请|沟通)|(?:投递|沟通|回复|发送|申请|提交|发布)(?:记录|历史|列表|状态|详情)|历史(?:沟通|投递|申请|回复)|草稿(?:箱|列表)?|消息(?:列表|中心)|沟通中)(?:\(?[0-9]{1,4}\)?)?|sent|outbox|drafts|applicationhistory|sentmessages|applicationstatus""")
    private val recordRole = setOf("TextView", "TabView", "ListItem", "MenuItem", "CheckedTextView", "Preference")
    private val recordId = Regex("""(?:^|[_.-])(?:history|record|records|status|drafts|outbox|sent|inbox)(?:$|[_.-])""")
    private val actionId = Regex("""(?:^|[_.-])(?:send|submit|post|publish|apply|upload|share|grant|allow|delete|remove|pay|confirm|approve|purchase|transfer|call|dial|commit|btn|button)(?:$|[_.-])""")
    private val quotes = Regex("""[「『“"]([^」』”"\n\r]{1,160})[」』”"]""")
    private val caseBreak = Regex("([a-z0-9])([A-Z])")
    private fun leaf(id: String) = caseBreak.replace(id.substringAfterLast('/'), "$1_$2").lowercase(Locale.ROOT)

    // A display label never turns a real send control into navigation. Check the native clickable
    // ancestor, hidden descriptions and actual resource independently in V2PlanScreen as well.
    fun recordSurface(text: String, role: String, id: String): Boolean {
        val key = leaf(id)
        return record.matches(PlanApplications.folded(text)) &&
            (role in recordRole || recordId.containsMatchIn(key)) && !actionId.containsMatchIn(key) &&
            !destructive.containsMatchIn(key) && !hiddenId(id)
    }

    fun protected(value: String): Boolean {
        val x = PlanApplications.folded(value)
        val policy = SafetyPreferences.current()
        if (GeneralExploreBoundary.isChallenge(x)) return true // CAPTCHA / challenge is always blocked
        val s1 = credentialSurface.containsMatchIn(x) || privateContext.containsMatchIn(x)
        val s2 = financialSurface.containsMatchIn(x)
        if (s1 && !policy.allowS1) return true
        if (s2 && !policy.allowS2) return true
        return false
    }
    fun hiddenId(value: String): Boolean {
        val policy = SafetyPreferences.current()
        val s1 = credentialSurface.containsMatchIn(value) || privateContext.containsMatchIn(value)
        val s2 = financialSurface.containsMatchIn(value)
        return (s1 && !policy.allowS1) || (s2 && !policy.allowS2)
    }

    // S1 = credentials / verification codes / biometrics; S2 = payment / funds. These decide
    // whether a protected surface keeps the whole-task human hold. Collection blocking is unchanged.
    private val credentialSurface = Regex("""密码|口令|验证码|校验码|密钥|私钥|助记词|一次性口令|短信码|交易码|安全码|生物认证|安全验证|身份验证|人脸验证|人脸识别|指纹|面容|解锁|安全中心|安全设置|隐私密码|钥匙串|登录凭据|授权码|密碼|驗證碼|password|passcode|passwd|passphrase|verification[_-]?code|credential|api[_-]?key|access[_-]?token|private[_-]?key|seed[_-]?phrase|mnemonic|authenticator|secret[_-]?key|captcha|auth[_-]?code|security[_-]?code|login[_-]?form|verify[_-]?identity|(?:^|[^a-z])(pin|otp|cvv|cvc|2fa|mfa)(?:$|[^a-z])""", RegexOption.IGNORE_CASE)
    private val financialSurface = Regex("""支付|付款|转账|转帐|充值|汇款|下单|结算|钱包|理财|金融|贷款|借贷|银行账户|证券|交易资产|加密货币|提现|银行卡|信用卡|轉帳|匯款|payment|pay[_-]?now|checkout|credit[_-]?card|banking|bank[_-]?card|transfer[_-]?money|wallet|crypto|brokerage|pay[_-]?code|billing""", RegexOption.IGNORE_CASE)

    /** Classify a protected-surface hit. "S1"/"S2" keep the human hold; "OTHER" is a protected
     * page that is neither credential nor financial (e.g. a profile/"我的" page) and may be left
     * with BACK. "" means the text is not protected at all. Fail-safe: unknown stays unclassified. */
    fun surfaceClass(value: String): String {
        val x = PlanApplications.folded(value)
        return when {
            GeneralExploreBoundary.isChallenge(x) || credentialSurface.containsMatchIn(x) -> "S1"
            financialSurface.containsMatchIn(x) -> "S2"
            protected(value) -> "OTHER"
            else -> ""
        }
    }
    fun safeLabel(text: String, limit: Int = 320): Boolean {
        if (text.codePointCount(0, text.length) > limit || text.any { it.isISOControl() }) return false
        if (SafetyPreferences.current().allowAllSensitive) return true
        return !secrets.containsMatchIn(text) &&
            !secrets.containsMatchIn(Normalizer.normalize(text, Normalizer.Form.NFKC)) &&
            SensitiveFilter.hitPortrait(text) == null
    }
    fun validGoal(text: String) = CloudApi.validIntent(text) && safeLabel(text, CloudApi.MAX_INTENT) && !protected(text)

    /**
     * Validates accumulated multi-turn steering transcripts (original goal + up to 3072 cp of
     * `DISPLAY_AMENDMENT` turns) so `V2PlanHistory.record()` never wipes amended tasks to `""`.
     */
    fun validTranscript(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        val cp = trimmed.codePointCount(0, trimmed.length)
        return cp in 1..4_096 && safeLabel(trimmed, 4_096) && !protected(trimmed)
    }

    fun prohibits(goal: String, target: String, recordOnly: Boolean = false): Boolean {
        val name = PlanApplications.folded(target)
        if (name.isBlank()) return false
        return denied.findAll(PlanApplications.folded(goal)).any { match ->
            val ban = match.groupValues[1]
            ban.contains(name) || (ban.length > 1 && name.contains(ban) && !recordOnly) ||
                (!recordOnly && negativeContact.containsMatchIn(ban) && outbound.containsMatchIn(name)) ||
                (destructive.containsMatchIn(ban) && destructive.containsMatchIn(name)) ||
                (mutate.containsMatchIn(ban) && mutate.containsMatchIn(name))
        }
    }

    private val navigationId = Regex("""(?:^|[_.-])(?:search|filter|breadcrumb|navigation|nav|tab|back)(?:$|[_.-])""")
    private val navigationRole = setOf("TabView", "Tab", "NavigationBarItemView", "SearchView")

    /** A learned tap is narrower than an ordinary tap. Check each native row
     * label and parent resource separately (no history or search exception). */
    fun safeNavigationPart(value: String): Boolean {
        if (value.isBlank()) return true
        val name = PlanApplications.folded(value)
        return safeLabel(value, 160) && !protected(value) && !actionId.containsMatchIn(leaf(value)) &&
            !commit.matches(name) && !outbound.containsMatchIn(name) && !destructive.containsMatchIn(name) &&
            !mutate.containsMatchIn(name) && IrreversibleDetector.matchName(value) == null
    }

    /** Ledger classification only. Talk-back labels from a whole search row can
     * mention settings changes while the native action merely opens the result. */
    fun navigationTap(item: PlanControl): Boolean {
        if (item.checked != null || item.editable || item.protectedParent) return false
        val own = PlanApplications.folded(item.text)
        val actual = listOf(own, leaf(item.resource), leaf(item.actionLabel.substringBefore(' ')))
            .joinToString(" ")
        if (commit.matches(own) || outbound.containsMatchIn(actual) || destructive.containsMatchIn(actual) ||
            mutate.containsMatchIn(own) || IrreversibleDetector.matchName(item.text) != null) return false
        return item.search || item.role in navigationRole || navigationId.containsMatchIn(leaf(item.resource)) ||
            navigationId.containsMatchIn(leaf(item.actionLabel.substringBefore(' ')))
    }

    // Universal visual & coordinate gesture guard: enforce ONLY S1/S2/S3 redlines
    // (controlled by SafetyPreferences). Any ordinary control or [0..1000] coordinate
    // gesture (tap/double_tap/long_press/swipe/drag/multi_touch/input_text/scroll) is allowed.
    fun guardVisual(goal: String, item: PlanControl, type: String, input: String? = null): Boolean {
        val policy = SafetyPreferences.current()
        val allowed = setOf(
            "tap", "double_tap", "long_press", "swipe", "drag",
            "multi_touch", "input_text", "scroll", "back", "home", "open_app", "wait",
        )
        if (type !in allowed) {
            throw PlanHalt("NO_ACTION_SUPPORT", "不支持这项屏幕操作。")
        }
        val shape = item.glyph?.shape
        if (!policy.allowS3) {
            val verbs = when (type) {
                "tap" -> listOf("点击", "tap", "click")
                "double_tap" -> listOf("双击", "double tap")
                "long_press" -> listOf("长按", "long press")
                "swipe", "scroll" -> listOf("滑动", "滑屏", "滚动", "swipe", "scroll")
                "drag" -> listOf("拖动", "拖拽", "drag")
                "multi_touch" -> listOf("多指", "multi touch")
                "input_text" -> listOf("输入", "填写", "input")
                else -> emptyList()
            }
            if (verbs.any { prohibits(goal, it) } || shape?.guardWords?.split(' ')?.any { prohibits(goal, it) } == true) {
                throw PlanHalt("USER_PROHIBITION", "本次指令禁止该手势。", "HELD")
            }
        }
        return guard(goal, item, input)
    }

    /** Reverse-lookup the smallest control box enclosing pure-vision normalized [0..1000] point (x, y). */
    fun hitControlAt(items: List<PlanControl>, x: Int?, y: Int?): PlanControl? {
        if (x == null || y == null || x !in 0..1000 || y !in 0..1000) return null
        return items.asSequence()
            .filter { it.bounds1000.size == 4 && x in it.bounds1000[0]..it.bounds1000[2] && y in it.bounds1000[1]..it.bounds1000[3] }
            .minByOrNull { ((it.bounds1000[2] - it.bounds1000[0]).coerceAtLeast(1)) * ((it.bounds1000[3] - it.bounds1000[1]).coerceAtLeast(1)) }
    }

    fun discoveryText(goal: String) = denied.replace(PlanApplications.folded(quotes.replace(goal, "")), "")
    /** Classify effects for reconciliation only. There is no allow-dictionary of user goals,
     * no one-field rule and no comparison of button or model-generated text with the goal. */
    fun guard(goal: String, item: PlanControl, input: String?): Boolean {
        val policy = SafetyPreferences.current()
        val labels = listOf(item.text, item.hint, leaf(item.resource), item.actionLabel)
        val target = labels.joinToString(" ") { PlanApplications.folded(it) }
        val history = recordSurface(item.text, item.role, item.resource)
        val danger = IrreversibleDetector.matchName(item.text)
        if (policy.allowAllSensitive) {
            return if (input != null) !item.search else
                item.checked != null || commit.matches(PlanApplications.folded(item.text)) ||
                    !history && (mutate.containsMatchIn(target) || outbound.containsMatchIn(target) ||
                        destructive.containsMatchIn(target) || danger != null)
        }
        if (!policy.allowS2 && (danger == IrrevAction.pay || danger == IrrevAction.order))
            throw PlanHalt("FINANCIAL_ACTION", "涉及财产操作，请亲自处理。")
        if (item.protectedParent || protected(target) || input != null && (!safeLabel(input, 160) || protected(input)))
            throw PlanHalt("PROTECTED_TARGET", "涉及账号、凭据或隐私，请亲自处理。")
        val changes = if (input != null) !item.search else
            item.checked != null || commit.matches(PlanApplications.folded(item.text)) ||
                !history && (mutate.containsMatchIn(target) || outbound.containsMatchIn(target) ||
                    destructive.containsMatchIn(target) || danger != null)
        if (!policy.allowS3 && (labels.any { prohibits(goal, it, history) } ||
            input != null && prohibits(goal, input) ||
            changes && prohibitEffect.containsMatchIn(PlanApplications.folded(goal))))
            throw PlanHalt("USER_PROHIBITION", "已阻止与本次明确禁令冲突的操作。", "HELD")
        return changes
    }
}
