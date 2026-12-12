package com.wangzan101.mika.cloud

import android.content.Context
import android.os.SystemClock
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.core.cloud.CloudHttpError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private fun JsonObject.string(name: String): String {
    val value = this[name] ?: return ""
    require(value is JsonPrimitive && value.isString)
    return value.content
}

internal class PlanProposal(reply: JsonObject, task: String, frame: PlanFrame, step: Int) {
    val id = reply.string("action_id")
    val type = reply.string("action_type")
    val targetRef = reply.string("target_ref")
    val text = reply.string("text")
    val direction = reply.string("direction")
    val packageName = reply.string("package_name")
    val reason = reply.string("reason")
    init {
        require(reply.keys.all { it in setOf("task_id", "step", "frame_id", "action_id", "action_type",
            "target_ref", "package_name", "text", "direction", "ttl_ms", "learning_allowed",
            "reuse_allowed", "knowledge_receipts", "reason") })
        require(reply.string("task_id") == task && reply["step"] == JsonPrimitive(step) &&
            reply.string("frame_id") == frame.id && reply["ttl_ms"] == JsonPrimitive(15_000) &&
            Regex("act_[0-9a-f]{32}").matches(id) && type in frame.caps)
        require((targetRef.isNotBlank()) == (type in setOf("tap", "input_text", "scroll", "finish")))
        require((packageName.isNotBlank()) == (type == "open_app"))
        require((text.isNotBlank()) == (type == "input_text" || type == "finish"))
        require(if (type == "scroll") direction in setOf("up", "down") else direction.isEmpty())
        require(type == "fail" || reason.isEmpty())
    }
}

internal class PlanStatus(
    val taskId: String, val scope: String, val step: Int, val state: String, val message: String,
    val unresolved: Boolean = false,
) {
    val running get() = state == "RUNNING"
    val held get() = state == "PAUSED_FOR_HUMAN"
}

private data class PlanReceipt(val id: String, val result: String, val reason: String = "", val resource: String = "") {
    fun wire() = buildJsonObject {
        put("action_id", id)
        put("result", result)
        if (reason.isNotEmpty()) put("reason", reason)
        if (resource.isNotEmpty()) put("target_resource", resource)
    }
}

internal fun planState(response: JsonObject, taskId: String, step: Int? = null): String {
    require(response.string("task_id") == taskId)
    if (step != null) require(response["step"] == JsonPrimitive(step))
    return response.string("state").also { require(it in setOf("RUNNING", "VERIFIED_DONE", "FAILED",
        "PAUSED_FOR_HUMAN", "UNKNOWN", "CANCELLED")) }
}

/** No user words, UI text, screen hashes, credentials or model responses on disk. An interrupted
 * issue always becomes a manual reconciliation barrier. There is deliberately no replay method. */
internal class PlanJournal(app: MikaApp) {
    private val prefs = app.getSharedPreferences("mika-plan-journal-v2", Context.MODE_PRIVATE)
    @Volatile private var failed = false
    @Synchronized fun pending(scope: String): String? {
        check(!failed)
        return prefs.getString(scope, null)?.substringBefore('|')?.also {
            check(Regex("task_[0-9a-f]{32}").matches(it))
        }
    }
    @Synchronized fun reserve(scope: String, id: String, action: String, step: Int) {
        check(!failed && pending(scope).let { it == null || it == id })
        val value = "$id|$action|$step"
        val ok = prefs.edit().putString(scope, value).commit() && prefs.getString(scope, null) == value
        if (!ok) failed = true
        check(ok)
    }
    @Synchronized fun settle(scope: String, id: String) {
        check(!failed)
        if (pending(scope) != id) return
        if (!prefs.edit().remove(scope).commit()) failed = true
        check(!failed)
    }

    /** Prior builds journaled a launch like a possible edit. Only clear its
     * local write barrier after matching all three fields to a closed,
     * launch-only UNKNOWN. No native operation or task result is changed. */
    suspend fun reconcileLaunch(scope: String, id: String, api: CloudApi, current: () -> Boolean): Boolean {
        val entry = synchronized(this) { if (failed) null else prefs.getString(scope, null) } ?: return false
        if (!Regex("task_[a-f0-9]{32}[|]act_[a-f0-9]{32}[|]1").matches(entry) ||
            entry.substringBefore('|') != id || !current()) return false
        val matches = try {
            withTimeoutOrNull(4_000) {
                val status = api.restrictedTo(current).planStatusV2(id)
                planState(status, id, 1) == "UNKNOWN" &&
                    status.string("unknown_open_digest") == planHash(("mika/unknown-open/v2|" + entry).toByteArray())
            } == true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        if (!matches || !current()) return false
        return synchronized(this) {
            if (failed || prefs.getString(scope, null) != entry) false else {
                settle(scope, id)
                true
            }
        }
    }
}

/** One newly generated ID per submission/revision. No reconstruction of an old grant on process
 * restart. The agent cannot name a control that this device didn't offer in the very same frame. */
internal class V2PlanEngine(
    private val app: MikaApp,
    source: ScreenAccessibility,
    private val scope: String,
    private val taskId: String,
    private val goal: String,
    private val apps: List<PlanApp>,
    private val client: CloudApi,
    private val journal: PlanJournal,
    private var consent: V2Consent,
    private val valid: () -> Boolean,
    private val render: (PlanStatus) -> Unit,
) {
    private val screen = V2PlanScreen(app, source, apps, goal, valid)
    private val expires = SystemClock.elapsedRealtime() + 295_000L
    private val used = mutableSetOf<String>()
    private val effects = mutableSetOf<String>()
    private val previousLabels = mutableSetOf<String>()
    private val entered = mutableSetOf<String>()
    private var pendingReceipt: PlanReceipt? = null
    private var proof = ""
    private var enteredPackage = ""
    private var landed = false
    private var touched = false
    private var issued = false
    private var step = 0
    var attempted = false
        private set

    private fun running() = valid() && SystemClock.elapsedRealtime() < expires
    private fun requireCurrent() = planRequire(running(), "SESSION_CHANGED", "任务已停止或已过期。")
    private fun status(state: String, msg: String) =
        PlanStatus(taskId, scope, step.coerceAtMost(15), state, msg, issued || touched && state != "VERIFIED_DONE")
    private fun progress(msg: String) = render(status("RUNNING", msg))

    private val recovery = V2PlanRecovery()

    private fun body(frame: PlanFrame?, index: Int, receipt: PlanReceipt?, resumeOf: String? = null) = buildJsonObject {
        put("task_id", taskId)
        put("step", index)
        put("goal", if (frame == null) "" else goal)
        put("frame_id", frame?.id ?: newPlanId())
        resumeOf?.let { put("resume_of", it) }
        put("app_package", frame?.pkg.orEmpty())
        put("app_version", frame?.version.orEmpty())
        put("apps", JsonArray(if (frame == null) emptyList() else apps.map(PlanApp::publicInfo)))
        put("controls", JsonArray(frame?.items.orEmpty().map(PlanControl::projected)))
        put("capabilities", JsonArray(frame?.caps.orEmpty().map { JsonPrimitive(it) }))
        put("learning_allowed", consent.learn)
        put("learning_epoch", consent.epoch)
        put("reuse_allowed", consent.reuse)
        receipt?.let { put("receipt", it.wire()) }
    }

    suspend fun execute(): PlanStatus {
        progress("正在核对本机状态")
        val live = client.restrictedTo(::running)
        try {
            delay(300)
            var frame = screen.stable()
            planRequire(frame.pkg == app.packageName, "STALE_ENTRY", "请在 Mika 首页开始任务。")
            for (index in 1..16) {
                requireCurrent()
                step = index
                progress(if (proof.isBlank()) "云端正在规划第 " + index.coerceAtMost(15) + " 步" else "正在核对最终回执")
                attempted = true
                val round = recovery.plan(live, taskId, index, frame, screen, expires, mayRefresh = {
                    running() && !issued && !touched && proof.isEmpty() && journal.pending(scope) == null
                }) { observation, resumeOf ->
                    val first = index == 1 && resumeOf == null
                    live.planV2(body(observation, index, pendingReceipt, resumeOf),
                        consent.distillHeader.takeIf { first }, consent.reuseHeader.takeIf { first })
                }
                frame = round.frame
                val response = round.response
                val started = round.started
                val received = SystemClock.elapsedRealtime()
                requireCurrent()
                currentCoroutineContext().ensureActive()
                if ("state" in response) {
                    val state = planState(response, taskId, index)
                    return when {
                        state == "VERIFIED_DONE" && pendingReceipt?.result == "VERIFIED" && proof.isNotBlank() -> {
                            journal.settle(scope, taskId)
                            status(state, "已核对：" + CloudDisplay.text(proof, "结果已在手机上复核"))
                        }
                        state == "PAUSED_FOR_HUMAN" -> status(state, "等待你接管操作。")
                        else -> status(if (state == "CANCELLED") state else "UNKNOWN",
                            "没有取得完整的完成证据，未重复执行。")
                    }
                }
                check(index <= 15 && proof.isEmpty() && received - started in 0..60_000L)
                val action = PlanProposal(response, taskId, frame, index)
                require(used.add(action.id))
                consent = consent.accepted(response)
                val deadline = minOf(received + 15_000L, started + 60_000L, expires)
                val target = frame.items.firstOrNull { it.ref == action.targetRef }
                try {
                    frame = apply(live, frame, action, deadline)
                    pendingReceipt = PlanReceipt(action.id, if (proof.isNotBlank()) "VERIFIED" else "APPLIED",
                        resource = target?.resource.orEmpty())
                } catch (e: PlanHalt) {
                    val verdict = if (issued) "UNKNOWN" else e.verdict
                    val code = when (e.reason) {
                        "USER_PROHIBITION" -> "EXPLICIT_FORBID"
                        "FINANCIAL_ACTION" -> "FINANCIAL_BLOCK"
                        "HUMAN_ACTION", "UNBOUND_DESTINATION" -> "SENSITIVE_ACTION"
                        "DELIVERY_NOT_VERIFIED", "WRITE_NOT_VERIFIED" -> "UNVERIFIED_EFFECT"
                        "PROTECTED_SCREEN", "STOP_PRIVATE_SURFACE" -> "SENSITIVE_PAGE"
                        "INPUT_OUTSIDE_GOAL", "EFFECT_OUTSIDE_GOAL" -> "UNAUTHORIZED_EFFECT"
                        "STALE_FRAME", "SCREEN_CHANGED" -> "PAGE_CHANGED"
                        "APP_OUTSIDE_GOAL", "APP_CHANGED" -> "SCOPE_CHANGED"
                        "AMBIGUOUS_BUTTON", "AMBIGUOUS_CONFIRM" -> "AMBIGUOUS_ACTION"
                        else -> "DEVICE_GUARD"
                    }
                    val r = PlanReceipt(action.id, verdict, code, target?.resource.orEmpty())
                    val result = live.planV2(body(null, index + 1, r))
                    return status(planState(result, taskId, index + 1), e.userMessage)
                }
            }
            error("STEP_LIMIT")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Only reconcile the terminal state. Never resend any native operation.
            val result = withContext(NonCancellable) {
                withTimeoutOrNull(4_000) {
                    runCatching {
                        if (attempted) planState(client.planStatusV2(taskId), taskId) else null
                    }.getOrNull()
                }
            }
            if (result == "VERIFIED_DONE" && proof.isNotEmpty() && pendingReceipt?.result == "VERIFIED") {
                journal.settle(scope, taskId)
                return status("VERIFIED_DONE", "已核对：" + CloudDisplay.text(proof, "结果已在手机上复核"))
            }
            val hint = when (e) {
                is PlanHalt -> e.userMessage
                is CloudHttpError -> when {
                    e.code in setOf("DEVICE_BUSY", "DAILY_QUOTA_EXHAUSTED", "DEVICE_NOT_ACTIVATED") -> cloudError(e.code)
                    e.status == 401 -> "云端凭据已失效，请检查设备授权。"
                    e.status == 429 -> "云端暂时限流，未重复操作。"
                    e.status == 404 || e.status == 400 -> "未收到新版云端协议的有效回执，请核对服务版本。"
                    e.status == 409 -> "本次任务或页面已失效，未重复操作。"
                    e.status == 422 -> "云端未能生成符合本机能力的安全操作。"
                    else -> "云端返回 " + e.status + "，本机已停止，未重复执行。"
                }
                else -> "未收到可核验的云端或手机回执，已停止本次任务。"
            }
            return status(result?.takeIf { it in setOf("FAILED", "CANCELLED", "PAUSED_FOR_HUMAN") } ?: "UNKNOWN", hint)
        }
    }

    private suspend fun apply(live: CloudApi, frame: PlanFrame, a: PlanProposal, deadline: Long): PlanFrame {
        if (a.type == "fail") {
            val why = when (a.reason) {
                "MISSING_CAPABILITY" -> "当前手机无法提供所需操作能力。"
                "EVIDENCE_MISSING" -> "没有足够的页面证据核实结果。"
                "USER_INPUT_NEEDED", "GOAL_AMBIGUOUS" -> "请明确目标应用、操作对象及要达到的结果。"
                else -> "没有找到可安全完成目标的路径。"
            }
            throw PlanHalt("NO_PATH", why, "FAILED")
        }
        if (a.type == "finish") {
            progress("正在独立复读结果")
            val item = frame.target(a.targetRef)
            val second = screen.stable()
            val fresh = second.target(a.targetRef)
            planRequire(landed && frame.same(second) && !item.editable && item.text.isNotBlank() &&
                item.text == a.text && item == fresh && (!PlanPrivacy.highRisk(item.text) ||
                    PlanPrivacy.recordSurface(item.text, item.role, item.resource) && !item.riskyParent) &&
                second.items.count { it.text == a.text && !it.editable && it.resource == item.resource &&
                    it.role == item.role } == 1 && SystemClock.elapsedRealtime() < deadline,
                "EVIDENCE_MISSING", "模型结果与当前页面不一致，未标记完成。")
            // An edit box echo, an already present label, or a screen title unrelated to the
            // requested edit cannot prove a new write. Unknown outcomes stay unknown.
            // Neither a status tab, a local draft nor any prior message is evidence of a new delivery.
            planRequire(!PlanPrivacy.requiresDeliveryEvidence(goal), "DELIVERY_NOT_VERIFIED",
                "没有收到与本次目标、内容和对象相符的送达证据，不会把页面文字当成已送达。")
            if (touched || PlanPrivacy.requiresWriteEvidence(goal)) {
                planRequire(entered.isNotEmpty() && a.text in entered && a.text !in previousLabels &&
                    enteredPackage == frame.pkg && frame.items.none { it.editable && it.filled } &&
                    !PlanPrivacy.genericCommit(item.text) && !PlanPrivacy.routine(item.text),
                    "WRITE_NOT_VERIFIED", "未独立确认写入后的新结果，请核对实际内容。")
            } else {
                planRequire(!item.clickable || !item.navigation && !PlanPrivacy.routine(item.text),
                    "EVIDENCE_MISSING", "操作入口不能作为任务完成证据。")
            }
            proof = a.text
            return second
        }
        if (a.type == "wait" || a.type == "observe") {
            progress("正在重新观察当前页面")
            delay(if (a.type == "wait") 850L else 220L)
            return screen.stable()
        }
        val target = a.targetRef.takeIf { it.isNotEmpty() }?.let(frame::target)
        val isEffect = when (a.type) {
            "open_app" -> {
                planRequire(apps.any { it.pkg == a.packageName } && a.packageName != frame.pkg,
                    "APP_NOT_REQUESTED", "没有授权打开该应用，或已在该应用中。")
                false
            }
            "tap", "input_text" -> {
                val item = requireNotNull(target)
                planRequire(if (a.type == "tap") item.clickable else item.editable, "NO_ACTION_SUPPORT",
                    "目标控件不支持所需操作。")
                planRequire(frame.items.count { it.resource == item.resource && it.role == item.role &&
                    it.text == item.text && it.clickable == item.clickable && it.editable == item.editable } == 1,
                    "AMBIGUOUS_BUTTON", "页面有多个相同控件，未猜测点击或输入。")
                PlanPrivacy.guard(goal, item, frame, if (a.type == "input_text") a.text else null,
                    entered.singleOrNull()?.takeIf { enteredPackage == frame.pkg })
            }
            "scroll" -> {
                planRequire(target?.scrollable == true, "NO_ACTION_SUPPORT", "此区域不能滚动。")
                false
            }
            "back" -> {
                planRequire(frame.pkg != app.packageName && frame.items.none { it.editable && it.filled },
                    "UNVERIFIED_EFFECT", "返回可能丢失或自动提交内容，已暂停。")
                false
            }
            else -> throw PlanHalt("UNSUPPORTED", "不支持该操作。", "REJECTED")
        }
        if (isEffect) {
            if (a.type == "input_text") {
                planRequire(a.text !in entered && a.text !in previousLabels &&
                    frame.items.none { !it.editable && it.text == a.text },
                    "EXISTING_VALUE", "已有同名内容或已填写过，未覆盖或重复写入。")
            }
            val key = planHash(listOf(frame.pkg, a.type, target?.resource, target?.text, a.text).joinToString("|").toByteArray())
            planRequire(effects.add(key), "DUPLICATE_EFFECT", "同一修改已经尝试过，未重复执行。")
        }
        progress(when (a.type) {
            "open_app" -> "正在打开本次目标应用"
            "tap" -> "正在核对目标控件"
            "input_text" -> "正在核对填写内容"
            "scroll" -> "正在浏览页面"
            else -> "正在返回上一页"
        })
        requireCurrent()
        val receipt = live.planStatusV2(taskId, a.id)
        planRequire(planState(receipt, taskId, step) == "RUNNING", "STALE_TASK", "任务已停止，未执行旧步骤。")
        journal.reserve(scope, taskId, a.id, step)
        currentCoroutineContext().ensureActive()
        screen.act(frame, a, deadline) {
            requireCurrent()
            issued = true
            if (isEffect) touched = true
        }
        delay(if (a.type == "open_app") 850L else 420L)
        val after = screen.stable(a.packageName.takeIf { a.type == "open_app" })
        if (a.type == "open_app") {
            planRequire(after.pkg == a.packageName, "UNVERIFIED_LAUNCH", "没有进入目标应用。")
            landed = true
        } else {
            planRequire(after.pkg == frame.pkg && after.stamp != frame.stamp,
                "MISSING_CHANGE", "未能核实页面变化，已停止，勿重复操作。")
        }
        if (a.type == "input_text") {
            val hash = planHash(a.text.toByteArray())
            planRequire(after.items.count { it.editable && it.valueHash == hash && it.resource == target?.resource } == 1,
                "INPUT_UNKNOWN", "未确认文本是否填入目标位置，请人工核对。")
            if (isEffect) {
                entered += a.text
                enteredPackage = frame.pkg
            }
        }
        issued = false
        if (!touched) journal.settle(scope, taskId)
        previousLabels.addAll(frame.items.filterNot { it.editable }.map { it.text })
        return after
    }
}
