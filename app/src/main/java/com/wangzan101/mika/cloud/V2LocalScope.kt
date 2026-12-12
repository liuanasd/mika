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
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun newPlanId() = UUID.randomUUID().toString().replace("-", "")
internal fun planHash(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
    .joinToString("") { "%02x".format(it.toInt() and 255) }

internal class PlanHalt(val reason: String, val userMessage: String, val verdict: String = "HELD") : Exception(reason)
internal fun planRequire(ok: Boolean, reason: String, message: String) {
    if (!ok) throw PlanHalt(reason, message)
}

internal data class PlanApp(
    val pkg: String, val label: String, val version: String, val signer: String, val component: ComponentName,
) {
    fun publicInfo() = buildJsonObject {
        put("package_name", pkg)
        put("label", label)
        put("version_code", version)
        put("signing_digest", signer)
    }

    /** Construct a fresh, pinned launcher Intent. No data, extras, URIs or component names from a model. */
    fun launchIntent() = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        .setComponent(component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

/** Only actual launchable labels and packages on this phone are eligible. The inventory is never sent.
 * A local choice only disambiguates the target, and cannot enable any otherwise prohibited action. */
internal object PlanApplications {
    private val packagePattern = Regex("""[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+""")
    private val excluded = Regex("(^|[._])(bank|wallet|alipay|pay|credential|authenticator|keychain|password|crypto|permissioncontroller|packageinstaller|securitycenter|keyguard)", RegexOption.IGNORE_CASE)
    private fun eligible(app: MikaApp, pkg: String, label: String): Boolean {
        val policy = app.appAccess.current()
        return pkg.length in 3..128 && packagePattern.matches(pkg) && pkg != app.packageName &&
            !pkg.startsWith("com.wangzan101.mika") && !excluded.containsMatchIn(pkg) &&
            label.length in 1..48 && PlanPrivacy.safeLabel(label) && !PlanPrivacy.protected(label) &&
            policy.denial(pkg) == null && policy.classifications[pkg]?.category != AppCategory.Finance
    }

    /** Never choose based on a workflow, exact supported task, or a backend-provided app list. */
    fun resolve(app: MikaApp, goal: String): Pair<List<PlanApp>, List<Pair<String, String>>> {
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
            (key.length >= 2 && sentence.contains(key)) || goal.contains(pkg)
        }.filter { (_, name) -> !PlanPrivacy.prohibits(goal, name) }
        val strongest = named.filterNot { (_, label) ->
            named.any { (_, larger) -> folded(larger) != folded(label) && folded(larger).contains(folded(label)) }
        }
        if (strongest.isEmpty()) {
            V2EntryDiscovery.find(pm, goal, available)?.let { (pkg, label) ->
                val entry = runCatching { bind(app, pkg, label) }.getOrNull()
                if (entry != null) return listOf(entry) to emptyList()
            }
        }
        if (strongest.isEmpty() || strongest.size > 8 || strongest.groupBy { folded(it.second) }.any { it.value.size > 1 })
            return emptyList<PlanApp>() to available
        return strongest.map { (pkg, name) -> bind(app, pkg, name) } to emptyList()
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
        return PlanApp(pkg, label, info.longVersionCode.toString(), planHash(requireNotNull(cert).toByteArray()), requireNotNull(launcher))
    }

    fun folded(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).filterNot { it.isWhitespace() || it.category == CharCategory.FORMAT }
}

/** Vetoes, not a dictionary of allowed user tasks. Neither data-use consent nor a proposal can relax these. */
internal object PlanPrivacy {
    private val privateData = Regex("""密码|口令|验证码|密钥|私钥|助记词|银行卡|信用卡|身份证|身份证号|安全码|交易码|短信码|一次性口令|身份证明|生物认证|安全验证|身份验证|人脸验证|密碼|驗證碼|轉帳|轉賬|匯款|password|passcode|passwd|(?:^|[^a-z])(pin|otp|cvv|cvc|2fa|mfa)(?:$|[^a-z])|verificationcode|credential|apikey|access[_-]?token|privatekey|seedphrase|mnemonic|authenticator|secretkey|captcha|支付|付款|转账|转帐|充值|汇款|下单|结算|钱包|理财|金融|贷款|借贷|银行卡|银行账户|证券|交易资产|加密货币|提现|payment|paynow|checkout|creditcard|banking|bankcard|transfermoney|wallet|crypto|brokerage""", RegexOption.IGNORE_CASE)
    private val secrets = Regex("""[\p{Cf}\p{Cs}]|\b[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}|(?:\d[ \-]*){7,}|[A-Za-z0-9_\-]{26,}|://|(?:sk|ghp|bearer)[-_ ][A-Za-z0-9_-]{5,}""", RegexOption.IGNORE_CASE)
    private val privateContext = Regex("""账号|账户|手机号|登录|登陆|注册|绑定|驗證|安全中心|安全设置|指纹|解锁|面容|实名|授权码|隐私密码|钥匙串|登录名|短信|通知内容|联系人|通话记录|电子邮件|登录凭据|account|username|login|signin|signup|authcode|fingerprint|securitycode|imei|serialnumber|ssid|phone_number|android_id|contact_name|avatar|chat_body|message_text|sender_name|addressbook""", RegexOption.IGNORE_CASE)
    private val denied = Regex("""(?:严禁|禁止|不允许|不要|不得|不能|不准|不用|不可|不去|不再|别|不|勿|切勿|don['’]?t|donot|never|without|mustnot|forbid)([^，。；！,.!;]{1,45})""", RegexOption.IGNORE_CASE)
    private val outbound = Regex("""发送|发信|发消息|发出|提交|发布|发表|投递|投简历|发简历|沟通|打招呼|分享|转发|应聘|拨打|拨号|呼叫|上传|同意|授予|授权|允许|开通|开会员|订阅|关注|加好友|邀请|确认订单|安装|允许访问|修改权限|解绑|导出|分享链接|开启服务|投稿|评论|回复|send|submit|applynow|upload|share|authorize|grant|accept|install|subscribe|publish|forward|invite|message|dial|callnow|agree|allow""", RegexOption.IGNORE_CASE)
    private val destructive = Regex("""删除|清理|清空|移除|卸载|注销|重置|还原|覆盖|替换|格式化|粉碎|抹掉|永久|恢复出厂|剪切|强行停止|恢复默认|remove|erase|delete|overwrite|replace|uninstall|reset|clearall|wipe|cleanup|destroy|discard|factoryreset""", RegexOption.IGNORE_CASE)
    private val commit = Regex("""^(确认|确定|保存|完成|好|好的|是|提交更改|应用|应用更改|继续|ok|yes|confirm|apply|save|done|continue|finish)$""", RegexOption.IGNORE_CASE)
    private val mutate = Regex("""新建|新增|保存|创建|编辑|添加|写入|粘贴|复制到|移动到|重命名|修改|更改|置顶|收藏|标记|设为|切换|启用|关闭功能|开启|下载到|保存到|create|newfolder|addnote|rename|edit|favorite|movehere|paste|copyto|additem|savetodisk|enable|disable""", RegexOption.IGNORE_CASE)
    private val navigation = Regex("""^(更多|更多选项|菜单|打开|返回|下一页|上一页|浏览|全部|展开|收起|搜索|查找|取消|跳过|稍后再说|切换视图|其他选项|导航|查看|查看详情|详情|文件|列表|选项|menu|options|more|moreoptions|search|back|open|nextpage|previouspage|cancel|skip|later|view|details|browse)$""", RegexOption.IGNORE_CASE)
    // These patterns only tighten the evidence required for a proposed finish. They must never
    // decide whether a task is admitted, whether an app may be opened, or whether an edit is allowed.
    private val needsWriteProof = Regex("""新建|新增|建立|建(?:一|个|立|文件|目录|名)|创建|编辑|添加|写入|记下|记录(?:一下|到|下|一条)|复制|拷贝|移动到|保存到|另存|命名|改(?:成|名|为)|标记为|create|rename|writeto|copyto|moveto|saveas""")
    private val prohibitEffect = Regex("""不修改|不改动|不写入|不保存|不创建|不新建|不要写|不能修改|只查看|仅查看|只看|只查询|只查|只读|readonly|donotchange|donotmodify""")
    private val negativeContact = Regex("""外发|发送|发出|投递|沟通|联系|回复|简历|消息|应聘|提交|send|submit|message|apply|contact|resume|^(?:发|投)$""")
    private val delivery = Regex("""发(?:送|给|到|消息|邮件|简历|一条)|投递|投简历|提交申请|立即沟通|打招呼|应聘|转发|发布到|send(?:to|a|the)|submitapplication|applynow""")
    private val preparation = Regex("""只(?:准备|拟|写|草拟|起草|编辑)|先(?:准备|拟|写|草拟|起草|编辑)|准备(?:沟通|发送|投递)|仅拟|草稿|拟稿|草拟|起草|draft""")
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
        return privateData.containsMatchIn(x) || privateContext.containsMatchIn(x) || GeneralExploreBoundary.isChallenge(x)
    }
    fun hiddenId(value: String) = privateContext.containsMatchIn(value) || privateData.containsMatchIn(value)
    fun safeLabel(text: String): Boolean = text.length <= 320 && !secrets.containsMatchIn(text) &&
        !secrets.containsMatchIn(Normalizer.normalize(text, Normalizer.Form.NFKC)) &&
        SensitiveFilter.hitPortrait(text) == null && text.none { it.isISOControl() }
    fun validGoal(text: String) = CloudApi.validIntent(text) && safeLabel(text) && !protected(text)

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

    fun discoveryText(goal: String) = denied.replace(PlanApplications.folded(quotes.replace(goal, "")), "")
    private fun affirmative(goal: String) = record.replace(discoveryText(goal), "")

    fun requiresWriteEvidence(goal: String): Boolean {
        val text = affirmative(goal)
        return !prohibitEffect.containsMatchIn(PlanApplications.folded(goal)) && needsWriteProof.containsMatchIn(text)
    }

    fun requiresDeliveryEvidence(goal: String): Boolean {
        val text = affirmative(goal)
        return delivery.containsMatchIn(text) && !preparation.containsMatchIn(text)
    }

    private fun denyChange(goal: String) = prohibitEffect.containsMatchIn(PlanApplications.folded(goal))

    /** The device, not a model or a remote flag, determines what the current control would do.
     * A user-originated request grants in-scope local work. No positive verb list is consulted. */
    fun guard(goal: String, item: PlanControl, frame: PlanFrame, input: String?, enteredHere: String?): Boolean {
        val name = PlanApplications.folded(item.text)
        val id = leaf(item.resource)
        val target = "$name $id"
        val recordOnly = recordSurface(item.text, item.role, item.resource)
        if (protected(target)) throw PlanHalt("PROTECTED_TARGET", "账号、凭据及财产相关操作不由 AI 执行。", "REJECTED")
        if (prohibits(goal, item.text, recordOnly) || prohibits(goal, id, recordOnly))
            throw PlanHalt("USER_PROHIBITION", "已阻止与本次明确禁令冲突的操作。", "REJECTED")

        // ACTION_SET_TEXT is a distinct primitive; it never clicks a button or sends an IME action.
        // Do not mistake an editable hint for a request to send. No existing value is replaced.
        if (input != null) {
            val literals = quotes.findAll(goal).map { it.groupValues[1] }.toList()
            planRequire(input.isNotBlank() && input.length <= 160 && goal.contains(input) && safeLabel(input) &&
                !protected(input) && !prohibits(goal, input) && !input.contains('/') && !input.contains('\\') &&
                !input.contains("..") && !input.contains('\n') && item.editable && !item.filled &&
                !item.riskyParent && (item.search || literals.isEmpty() || input in literals),
                "INPUT_OUTSIDE_GOAL", "只能在可核对的空白输入框填入你本次给出的内容。")
            if (!item.search && denyChange(goal))
                throw PlanHalt("USER_PROHIBITION", "本次要求明确限制了修改，未填写内容。", "REJECTED")
            return !item.search
        }

        val danger = IrreversibleDetector.matchName(item.text)
        if (danger == IrrevAction.pay || danger == IrrevAction.order)
            throw PlanHalt("FINANCIAL_ACTION", "已阻止可能涉及财产的操作。", "REJECTED")
        if (!recordOnly && (outbound.containsMatchIn(target) || danger == IrrevAction.send || danger == IrrevAction.submit))
            throw PlanHalt("UNBOUND_DESTINATION", "无法独立核对收件方、内容和发送范围，未执行此操作。")
        if (item.riskyParent || destructive.containsMatchIn(target) || (!recordOnly && danger != null))
            throw PlanHalt("HUMAN_ACTION", "无法安全核实这个控件的实际后果，已在点击前暂停。")
        if (recordOnly && !item.toggle) return false

        val confirm = commit.matches(name)
        val change = confirm || mutate.containsMatchIn(target) || item.toggle
        if (change && denyChange(goal))
            throw PlanHalt("USER_PROHIBITION", "本次要求明确限制了修改，未点击。", "REJECTED")
        if (item.toggle)
            throw PlanHalt("UNVERIFIED_EFFECT", "无法核对这个开关对应的实际变化，未点击。")
        if (confirm || change && enteredHere != null) {
            // A label such as 确定 is not proof of what will be submitted. Require an exact fresh
            // readback of the only filled field in this app and no other high-risk action context.
            val value = enteredHere?.let { planHash(it.toByteArray()) }
            val field = frame.items.singleOrNull { it.editable && it.filled }
            planRequire(value != null && field != null && field.valueHash == value && !field.search &&
                !frame.uncertainCommit && frame.filledFields == 1 && (item.routineContext || confirm),
                "AMBIGUOUS_CONFIRM", "不能确认当前提交的对象和填写内容与这次要求一致，未点击。")
        }
        if (!change && !item.navigation && !navigation.matches(name) && !goal.contains(item.text, true))
            throw PlanHalt("AMBIGUOUS_BUTTON", "无法核对该按钮的实际作用，未点击。")
        return change
    }

    fun highRisk(value: String) = protected(value) || destructive.containsMatchIn(value) ||
        outbound.containsMatchIn(value) || IrreversibleDetector.matchName(value) != null
    fun routine(value: String) = mutate.containsMatchIn(value)
    fun genericCommit(value: String) = commit.matches(PlanApplications.folded(value))
}
