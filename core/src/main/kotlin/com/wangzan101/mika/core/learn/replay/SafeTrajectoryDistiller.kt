package com.wangzan101.mika.core.learn.replay

import com.wangzan101.mika.core.run.record.RunEvent
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 通用安全轨迹蒸馏器：
 * 1. 自动剔除只读/失败/回溯/重复尝试等无效探索步；
 * 2. 严格区分静态确定性导航与动态列表/外发/支付/确认类高危动作：
 *    - 遇动态列表点击、外发消息、支付、改密、删号或 AWAITING_HUMAN，仅允许截断保留其前置静态导航片段；
 *    - 若无安全静态前置片段，标记为 `non_replayable`，严禁盲目回放。
 */
object SafeTrajectoryDistiller {

    const val MIN_MATCH_SIMILARITY = 0.78

    private val json = Json { ignoreUnknownKeys = true }
    private val NON_ACTION_TOOLS = setOf(
        "phone_observe", "phone_list_elements", "phone_wait", "phone_screenshot",
        "phone_list_apps", "observe", "list_elements", "read_screen", "wait", "diagnose",
    )
    private val ALLOWED_REPLAY_TOOLS = setOf(
        "phone_tap", "phone_launch_app", "phone_open_link", "phone_back", "phone_press_key",
    )
    private val BACK_KEYS = setOf("back", "keycode_back", "4")

    /** 通用高危/外发/状态易变动词（零特定业务硬编码）。 */
    private val UNSAFE_ACTION_REGEX = Regex(
        "(?i)(\\b(pay|payment|purchase|checkout|transfer|remit|place_order|confirm_order|buy|send|submit|apply|post|publish|" +
            "broadcast|delete|remove|uninstall|wipe|logout|sign_out|password|passcode|otp|verify)\\b|" +
            "支付|付款|转账|汇款|充值|下单|购买|结算|发送|提交|发布|群发|删除|卸载|注销|退出登录|密码|验证码|修改密码|确认发送|确认提交)",
    )

    /** 动态信息流/卡片/推荐列表的典型 resourceId 特征。 */
    private val DYNAMIC_FEED_ID_REGEX = Regex(
        "(?i)(recycler|feed|card|list_item|item_container|item_root|post_item|article_item|recommend_item|timeline|waterfall|banner_ad)",
    )

    private val WHITESPACE_AND_PUNCT = Regex("[\\p{Punct}\\p{IsPunctuation}\\s]+")

    data class RawRecordedStep(
        val stepIndex: Int,
        val tool: String,
        val action: String,
        val resourceId: String?,
        val text: String?,
        val contentDesc: String?,
        val beforePackage: String?,
        val afterPackage: String?,
        val beforeTexts: List<String>,
        val afterTexts: List<String>,
        val argsJson: String,
        val effective: Boolean,
        val uniqueAtRecord: Boolean,
        val protectedScreen: Boolean,
        val outward: Boolean,
    )

    fun normalizeIntent(raw: String): String {
        val cleaned = raw.trim().lowercase().replace(WHITESPACE_AND_PUNCT, " ").trim()
        return cleaned.take(180)
    }

    fun stableId(normalizedIntent: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(normalizedIntent.toByteArray(Charsets.UTF_8))
        return "traj_" + digest.take(10).joinToString("") { "%02x".format(it) }
    }

    fun intentSimilarity(a: String, b: String): Double {
        if (a.isBlank() || b.isBlank()) return 0.0
        if (a == b) return 1.0
        val sa = bigrams(a)
        val sb = bigrams(b)
        if (sa.isEmpty() || sb.isEmpty()) return 0.0
        val inter = sa.intersect(sb).size.toDouble()
        val union = sa.union(sb).size.toDouble()
        return if (union <= 0.0) 0.0 else inter / union
    }

    private fun bigrams(s: String): Set<String> {
        val compact = s.replace(" ", "")
        if (compact.length <= 2) return setOf(compact)
        return (0 until compact.length - 1).map { compact.substring(it, it + 2) }.toSet()
    }

    /** 校验单步是否满足静态确定性导航安全红线。 */
    fun isSafeStaticStep(
        step: DistilledStep,
        uniqueAtRecord: Boolean = true,
        outward: Boolean = false,
        protectedScreen: Boolean = false,
    ): Boolean {
        if (outward || protectedScreen) return false
        if (step.tool !in ALLOWED_REPLAY_TOOLS) return false

        val semanticBlob = listOfNotNull(step.action, step.text, step.contentDesc, step.resourceId, step.argsJson).joinToString(" ")
        if (UNSAFE_ACTION_REGEX.containsMatchIn(semanticBlob)) return false

        if (step.tool == "phone_tap") {
            if (!uniqueAtRecord) return false
            val hasAnchor = !step.resourceId.isNullOrBlank() || !step.text.isNullOrBlank() || !step.contentDesc.isNullOrBlank()
            if (!hasAnchor) return false
            // 过长文本通常是动态列表项内容（帖子标题、聊天消息、商品详情），禁止盲目回放
            val labelLen = maxOf(step.text?.length ?: 0, step.contentDesc?.length ?: 0)
            if (labelLen > 24) return false
            if (!step.resourceId.isNullOrBlank() && DYNAMIC_FEED_ID_REGEX.containsMatchIn(step.resourceId)) {
                return false
            }
        }
        return true
    }

    /** 从原始运行事件流蒸馏出安全轨迹（或标记为 non_replayable）。 */
    fun distillFromRun(
        goal: String,
        events: List<RunEvent>,
        entryIntentUri: String? = null,
        entryPackage: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        id: String? = null,
    ): DistilledTrajectory? {
        val normalized = normalizeIntent(goal)
        if (normalized.isBlank()) return null

        val outwardSteps = events.filterIsInstance<RunEvent.Activity>()
            .filter { it.outward || it.failed }
            .map { it.step }
            .toSet()

        val firstApprovalStep = events.mapNotNull { ev ->
            when (ev) {
                is RunEvent.Confirmation -> Int.MIN_VALUE
                is RunEvent.State -> if (ev.name.contains("approval", ignoreCase = true) || ev.name.contains("awaiting_human", ignoreCase = true)) {
                    Int.MIN_VALUE
                } else null
                else -> null
            }
        }.minOrNull()

        val rawSteps = events.filterIsInstance<RunEvent.ActionTarget>().map { ev ->
            RawRecordedStep(
                stepIndex = ev.step,
                tool = ev.tool,
                action = ev.tool.removePrefix("phone_"),
                resourceId = ev.target?.resourceId,
                text = ev.target?.name?.trim()?.ifEmpty { null },
                contentDesc = null,
                beforePackage = ev.before.packageName,
                afterPackage = ev.after.packageName,
                beforeTexts = ev.before.texts,
                afterTexts = ev.after.texts,
                argsJson = ev.argsJson,
                effective = ev.effective,
                uniqueAtRecord = ev.target?.uniqueAtRecord ?: true,
                protectedScreen = ev.protected,
                outward = ev.step in outwardSteps,
            )
        }

        return distillFromRawSteps(
            goal = goal,
            rawSteps = rawSteps,
            entryIntentUri = entryIntentUri,
            entryPackage = entryPackage,
            firstApprovalStep = firstApprovalStep,
            nowMs = nowMs,
            id = id,
        )
    }

    /** 便于核心单测直接调用的纯数据结构蒸馏入口。 */
    fun distillFromRawSteps(
        goal: String,
        rawSteps: List<RawRecordedStep>,
        entryIntentUri: String? = null,
        entryPackage: String? = null,
        firstApprovalStep: Int? = null,
        nowMs: Long = System.currentTimeMillis(),
        id: String? = null,
    ): DistilledTrajectory? {
        val normalized = normalizeIntent(goal)
        if (normalized.isBlank()) return null

        // 1. 剔除只读与无效/失败重试步
        val effectiveSteps = rawSteps.filter { it.effective && it.tool !in NON_ACTION_TOOLS }

        // 2. 折叠「点错进入 -> 立刻按返回回到原页」的死胡同回溯
        val noBacktracks = ArrayList<RawRecordedStep>(effectiveSteps.size)
        var idx = 0
        while (idx < effectiveSteps.size) {
            val cur = effectiveSteps[idx]
            val next = effectiveSteps.getOrNull(idx + 1)
            if (next != null && isBackStep(next) && samePage(cur.beforePackage, cur.beforeTexts, next.afterPackage, next.afterTexts)) {
                idx += 2
                continue
            }
            noBacktracks += cur
            idx++
        }

        // 3. 折叠同一目标上的重复尝试（保留最后一次有效动作）
        val deduped = ArrayList<RawRecordedStep>(noBacktracks.size)
        for (st in noBacktracks) {
            val prev = deduped.lastOrNull()
            if (prev != null && prev.tool == st.tool && prev.beforePackage == st.beforePackage &&
                prev.resourceId == st.resourceId && prev.text == st.text && prev.argsJson == st.argsJson
            ) {
                deduped[deduped.lastIndex] = st
            } else {
                deduped += st
            }
        }

        // 4. 提取入口（显式直达 Intent 或首步 phone_launch_app / phone_open_link）
        var resolvedEntryUri = entryIntentUri
        var resolvedEntryPkg = entryPackage
        var bodyStart = 0
        val first = deduped.firstOrNull()
        if (resolvedEntryUri == null && first != null && first.tool == "phone_open_link") {
            val args = parseArgs(first.argsJson)
            val act = (args?.get("action") as? JsonPrimitive)?.contentOrNull
            val uri = (args?.get("uri") as? JsonPrimitive)?.contentOrNull
            val pkg = (args?.get("package") as? JsonPrimitive)?.contentOrNull
            resolvedEntryUri = uri ?: act?.let { "action:$it" }
            if (resolvedEntryPkg == null) resolvedEntryPkg = pkg ?: first.afterPackage
            bodyStart = 1
        } else if (resolvedEntryPkg == null && first != null && first.tool == "phone_launch_app") {
            val args = parseArgs(first.argsJson)
            resolvedEntryPkg = (args?.get("package") as? JsonPrimitive)?.contentOrNull ?: first.afterPackage
            bodyStart = 1
        }

        // 5. 安全前缀截断：仅保留首个高危/动态/外发/审批步之前的静态确定性导航片段
        val safePrefix = mutableListOf<DistilledStep>()
        var hitUnsafe = false
        for (st in deduped.drop(bodyStart)) {
            if (firstApprovalStep != null && st.stepIndex >= firstApprovalStep) {
                hitUnsafe = true
                break
            }
            val candidate = DistilledStep(
                tool = st.tool,
                action = st.action,
                resourceId = st.resourceId,
                text = st.text,
                contentDesc = st.contentDesc,
                expectedPackage = st.beforePackage ?: resolvedEntryPkg,
                expectedPageTexts = st.afterTexts.take(4),
                argsJson = st.argsJson,
            )
            if (!isSafeStaticStep(candidate, uniqueAtRecord = st.uniqueAtRecord, outward = st.outward, protectedScreen = st.protectedScreen)) {
                hitUnsafe = true
                break
            }
            safePrefix += candidate
        }

        // 入口若本身含敏感动作（例如直接涉及付款/改密指令）或既无静态步骤又无安全入口，则标记为 non_replayable
        val entryUnsafe = (firstApprovalStep != null && firstApprovalStep <= 0) ||
            (resolvedEntryUri != null && UNSAFE_ACTION_REGEX.containsMatchIn(resolvedEntryUri))
        val hasSafeNavigation = !entryUnsafe && (safePrefix.isNotEmpty() || resolvedEntryUri != null || resolvedEntryPkg != null)

        // 若任务命中高危动作且连入口都没有安全的静态导航片段，强制 non_replayable
        val policy = if (hasSafeNavigation && !(hitUnsafe && safePrefix.isEmpty() && resolvedEntryUri == null && resolvedEntryPkg == null)) {
            ReplayPolicy.SAFE_STATIC
        } else {
            ReplayPolicy.NON_REPLAYABLE
        }

        return DistilledTrajectory(
            id = id ?: stableId(normalized),
            normalizedIntent = normalized,
            entryPackage = resolvedEntryPkg,
            entryIntentUri = resolvedEntryUri,
            stepsJson = DistilledTrajectory.encodeSteps(if (policy == ReplayPolicy.SAFE_STATIC) safePrefix else emptyList()),
            successCount = 1,
            failCount = 0,
            lastUsedAt = nowMs,
            replayPolicy = policy.wire,
        )
    }

    private fun isBackStep(step: RawRecordedStep): Boolean {
        if (step.tool == "phone_back") return true
        if (!step.tool.contains("key", ignoreCase = true)) return false
        val key = (parseArgs(step.argsJson)?.get("key") as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase() ?: return false
        return key in BACK_KEYS
    }

    private fun samePage(pkgA: String?, textsA: List<String>, pkgB: String?, textsB: List<String>): Boolean {
        if (pkgA != null && pkgB != null && pkgA != pkgB) return false
        if (textsA.isEmpty() || textsB.isEmpty()) return pkgA != null && pkgA == pkgB
        val overlap = textsA.count { it in textsB }
        return overlap >= minOf(2, textsA.size, textsB.size)
    }

    private fun parseArgs(raw: String): JsonObject? =
        runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
}
