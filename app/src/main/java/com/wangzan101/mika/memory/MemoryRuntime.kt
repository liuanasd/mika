package com.wangzan101.mika.memory

import android.content.Context
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.core.learn.memory.LocalPortraitMemoryProvider
import com.wangzan101.mika.core.learn.memory.Mem0RestMemoryProvider
import com.wangzan101.mika.core.learn.memory.MemoryItem
import com.wangzan101.mika.core.learn.memory.MemoryNote
import com.wangzan101.mika.core.learn.memory.MemoryProvider
import com.wangzan101.mika.core.learn.memory.MemoryProviderKind
import com.wangzan101.mika.core.learn.memory.MemoryStore
import com.wangzan101.mika.core.learn.memory.MistakeDistiller
import com.wangzan101.mika.core.learn.memory.MistakeLedgerStore
import com.wangzan101.mika.core.learn.memory.MistakeReviewInput
import com.wangzan101.mika.core.learn.memory.PortraitDistiller
import com.wangzan101.mika.core.learn.memory.PortraitSessionTriggerTracker
import com.wangzan101.mika.core.learn.memory.PortraitTriggerKind
import com.wangzan101.mika.core.learn.memory.ProfileStore
import com.wangzan101.mika.core.learn.memory.TaskMemoryStore
import com.wangzan101.mika.core.learn.memory.UserPortraitStore
import com.wangzan101.mika.core.learn.skills.SkillNote
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.settings.KeystoreKeyCipher
import com.wangzan101.mika.settings.MemorySettings
import com.wangzan101.mika.skills.PersonalSkillFiles
import com.wangzan101.mika.knowledge.AppKnowledgeFiles
import com.wangzan101.mika.knowledge.FileScreenMapStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class DistillStatusRecord(
    val atMs: Long = 0L,
    val source: String = "",
    val ok: Boolean = true,
    val addedCore: Int = 0,
    val addedCandidate: Int = 0,
    val updated: Int = 0,
    val deleted: Int = 0,
    val fallback: Boolean = false,
    val detail: String = "",
)

/** 一次运行结束后结果卡片下的提示;按运行编号挂到那一问一答上。 */
data class RunNotes(
    val conversationId: String,
    val runId: String,
    val memoryNotes: List<MemoryNote> = emptyList(),
    val usedMemory: List<String> = emptyList(),
    val skillNotes: List<SkillNote> = emptyList(),
)

/** 打开「记忆与技能」的请求(结果卡片上点「看看」):[draftId] 是要看的技能草稿。 */
data class MemoryOpen(val draftId: String? = null)

/**
 * 记忆存储、个人技能、开关与结果卡片提示。由 App 建一份、经 [Owner] 给出:并行的几个任务共用同一个 [MemoryStore],
 * 写入由它自己的锁串行。第一次取用会读盘解密,别在主线程上调。
 */
class MemoryRuntime(context: Context) {
    private val app = context.applicationContext

    /** Generic task memory and action WAL. Instantiate lazily; SQLite I/O belongs on a worker. */
    internal val taskDatabase by lazy { TaskMemoryDatabase(app, KeystoreKeyCipher(KEY_ALIAS)) }

    /** Hash the conversation scope; SQLite never sees a conversation identifier or user text in row keys. */
    private fun projectionScope(conversationId: String): String =
        "derived:" + java.security.MessageDigest.getInstance("SHA-256")
            .digest(conversationId.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    @Synchronized
    internal fun refreshStartupPreferences(conversationId: String): Boolean {
        if (!settings().switches.value.useMemory) return false
        val source = store()
        if (!source.reloadIfNeeded()) return false
        val preferences = com.wangzan101.mika.core.learn.memory.StartupPreferenceProjection
            .select(source.items.value, conversationId).map { it.content }.distinct()
        taskDatabase.replaceProjectedPreferences(projectionScope(conversationId), preferences)
        return true
    }

    /** Freeze applicable rows once before the first model request so cacheable bytes stay stable. */
    @Synchronized
    internal fun startupTaskPrefix(conversationId: String, relevantApps: List<String>): String? {
        if (!refreshStartupPreferences(conversationId)) return null
        val atMs = System.currentTimeMillis()
        val preferences = listOf(projectionScope(conversationId), "global").flatMap {
            taskDatabase.scopedPreferences(it, atMs)
        }.distinct().filter { com.wangzan101.mika.core.learn.memory.SensitiveFilter.hitPortrait(it) == null }
        val suggestions = relevantApps.distinct().take(3).flatMap { pkg ->
            val version = appVersion(pkg) ?: return@flatMap emptyList()
            taskDatabase.startupSelectors(pkg, version)
                .filter { it.startsWith("$pkg:id/") && it.length <= 100 && RESOURCE_ID.matches(it) }
        }.distinct().take(4)
        val sections = buildList {
            fun addPreference(value: String) {
                add("Preference: " + com.wangzan101.mika.core.learn.memory.StartupMemoryPrefix.clip(value, 90))
            }
            preferences.firstOrNull()?.let(::addPreference)
            suggestions.firstOrNull()?.let { add("Historical UI selector (verify on screen): $it") }
            preferences.drop(1).forEach(::addPreference)
        }
        return com.wangzan101.mika.core.learn.memory.StartupMemoryPrefix.freeze(sections)
    }

    private fun appVersion(pkg: String): String? {
        @Suppress("DEPRECATION")
        return runCatching { app.packageManager.getPackageInfo(pkg, 0).versionCode.toString() }.getOrNull()
    }

    /** Called by asynchronous teardown. Learn only verified, effective, non-sensitive navigations. */
    internal fun learnVerifiedSelectors(events: List<com.wangzan101.mika.core.run.record.RunEvent>) {
        if (!settings().switches.value.useMemory) return
        val versions = mutableMapOf<String, String?>()
        val seen = mutableSetOf<TaskMemoryDatabase.MapKey>()
        val blocked = events.filterIsInstance<com.wangzan101.mika.core.run.record.RunEvent.Activity>()
            .filter { it.outward || it.failed }.map { it.step }.toSet()
        for (event in events.filterIsInstance<com.wangzan101.mika.core.run.record.RunEvent.ActionTarget>()) {
            if (event.step in blocked || event.protected || event.incomplete || !event.effective || event.tool != "phone_tap") continue
            val pkg = event.before.packageName ?: continue
            if (event.after.packageName != pkg || event.before.texts.isEmpty() || event.before == event.after) continue
            val target = event.target?.takeIf { it.uniqueAtRecord } ?: continue
            val semantic = (listOf(target.name) + event.before.texts + event.after.texts).joinToString(" ")
            if (com.wangzan101.mika.core.learn.memory.SensitiveFilter.hitPortrait(semantic) != null ||
                com.wangzan101.mika.core.safety.gate.SensitiveActionRules.classify(null, null, null, semantic) != null) continue
            val selector = target.resourceId ?: continue
            // Only stable resource IDs, never visible labels, freeform content, or action arguments.
            if (!selector.startsWith("$pkg:id/") || selector.length > 192 || !RESOURCE_ID.matches(selector)) continue
            val version = versions.getOrPut(pkg) { appVersion(pkg) } ?: continue
            val signature = com.wangzan101.mika.core.screen.map.ScreenId.run { of(pkg, signature(event.before.texts)) }
            val key = TaskMemoryDatabase.MapKey(pkg, version, signature, selector)
            if (seen.add(key)) taskDatabase.recordSelectorSuccess(key, true, true, event.atMs)
        }
    }

    private var file: EncryptedMemoryFile? = null
    private var store: MemoryStore? = null
    private var skills: PersonalSkillFiles? = null
    private var settings: MemorySettings? = null
    private var profile: ProfileStore? = null
    private var appKnowledge: AppKnowledgeFiles? = null
    private var screenMaps: FileScreenMapStore? = null
    private var taskMemoryFile: TaskMemoryFile? = null
    private var taskMemory: TaskMemoryStore? = null
    private var portraitBackend: EncryptedPortraitBackend? = null
    private var portraitStore: UserPortraitStore? = null
    private var mistakeBackend: EncryptedMistakeBackend? = null
    private var mistakeLedgerStore: MistakeLedgerStore? = null
    private var appExperienceStore: com.wangzan101.mika.core.learn.memory.AppExperienceStore? = null
    private var genericFactStore: com.wangzan101.mika.core.learn.memory.GenericFactMemoryStore? = null
    private var localProvider: LocalPortraitMemoryProvider? = null
    private val distillJobs = ConcurrentHashMap<String, Job>()
    private val portraitTracker = PortraitSessionTriggerTracker()
    private val statusJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val portraitStatusFile = File(app.filesDir, "memory/portrait_distill_status.json")
    private val mistakeStatusFile = File(app.filesDir, "memory/mistake_review_status.json")

    /** 任务收尾后的学习在这里跑:不随服务退出而取消。 */
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _lastPortraitDistillStatus = MutableStateFlow(readStatusFile(portraitStatusFile))
    val lastPortraitDistillStatus: StateFlow<DistillStatusRecord?> = _lastPortraitDistillStatus.asStateFlow()

    private val _lastMistakeReviewStatus = MutableStateFlow(readStatusFile(mistakeStatusFile))
    val lastMistakeReviewStatus: StateFlow<DistillStatusRecord?> = _lastMistakeReviewStatus.asStateFlow()

    private fun readStatusFile(f: File): DistillStatusRecord? = runCatching {
        if (!f.isFile) return null
        statusJson.decodeFromString(DistillStatusRecord.serializer(), f.readText())
    }.getOrNull()

    private fun recordPortraitStatus(rec: DistillStatusRecord) {
        _lastPortraitDistillStatus.value = rec
        runCatching {
            portraitStatusFile.parentFile?.mkdirs()
            AtomicFiles.write(portraitStatusFile, statusJson.encodeToString(DistillStatusRecord.serializer(), rec).toByteArray(Charsets.UTF_8), durable = false)
        }
    }

    private fun recordMistakeStatus(rec: DistillStatusRecord) {
        _lastMistakeReviewStatus.value = rec
        runCatching {
            mistakeStatusFile.parentFile?.mkdirs()
            AtomicFiles.write(mistakeStatusFile, statusJson.encodeToString(DistillStatusRecord.serializer(), rec).toByteArray(Charsets.UTF_8), durable = false)
        }
    }

    private val _notes = MutableStateFlow<Map<String, RunNotes>>(emptyMap())
    /** 运行编号 → 提示;界面据此在结果卡片下显示。 */
    val notes: StateFlow<Map<String, RunNotes>> = _notes.asStateFlow()

    private val _open = MutableStateFlow<MemoryOpen?>(null)
    val openRequest: StateFlow<MemoryOpen?> = _open.asStateFlow()

    fun requestOpen(o: MemoryOpen?) { _open.value = o }

    fun publish(n: RunNotes) = _notes.update { it + (n.runId to n) }

    /**
     * 记忆条目,给结果卡片现取提示文字。第一次取用时在后台读盘解密,读出之前是空的;
     * 之后跟着存储变。
     */
    fun items(): StateFlow<List<MemoryItem>> {
        val out = MutableStateFlow<List<MemoryItem>>(emptyList())
        scope.launch(Dispatchers.IO) { runCatching { store() }.getOrNull()?.items?.collect { out.value = it } }
        return out.asStateFlow()
    }

    @Synchronized fun file(): EncryptedMemoryFile =
        file ?: EncryptedMemoryFile(app.filesDir, KeystoreKeyCipher(KEY_ALIAS), System::currentTimeMillis).also { file = it }

    @Synchronized fun store(): MemoryStore =
        store ?: MemoryStore(
            file(), System::currentTimeMillis, { UUID.randomUUID().toString() },
            // 每次保存时现读开关:用户在页面上一改就生效
            inferenceAllowed = { settings().switches.value.inferMemories },
        ).also { store = it }

    @Synchronized fun skills(): PersonalSkillFiles =
        skills ?: PersonalSkillFiles(app.filesDir).also { skills = it }

    @Synchronized fun profile(): ProfileStore =
        profile ?: ProfileStore(FileProfileBackend(File(app.filesDir, "memory/profile.bin"), KeystoreKeyCipher(KEY_ALIAS)), ids = { UUID.randomUUID().toString() }).also { profile = it }

    @Synchronized fun appKnowledge(): AppKnowledgeFiles =
        appKnowledge ?: AppKnowledgeFiles(app.filesDir).also { appKnowledge = it }

    @Synchronized fun screenMaps(): FileScreenMapStore =
        screenMaps ?: FileScreenMapStore(app.filesDir).also { screenMaps = it }

    @Synchronized fun settings(): MemorySettings =
        settings ?: MemorySettings(File(app.filesDir, "memory_settings.json")).also { settings = it }

    @Synchronized fun taskMemoryFile(): TaskMemoryFile =
        taskMemoryFile ?: TaskMemoryFile(app.filesDir, KeystoreKeyCipher(KEY_ALIAS), System::currentTimeMillis).also { taskMemoryFile = it }

    @Synchronized fun taskMemory(): TaskMemoryStore =
        taskMemory ?: TaskMemoryStore(taskMemoryFile(), System::currentTimeMillis, { UUID.randomUUID().toString() }).also { taskMemory = it }

    @Synchronized fun portraitBackend(): EncryptedPortraitBackend =
        portraitBackend ?: EncryptedPortraitBackend(File(app.filesDir, "memory/portrait.bin"), KeystoreKeyCipher(KEY_ALIAS)).also {
            portraitBackend = it
        }

    @Synchronized fun portraitStore(): UserPortraitStore =
        portraitStore ?: UserPortraitStore(
            persistence = portraitBackend(),
            clock = System::currentTimeMillis,
            ids = { UUID.randomUUID().toString().take(8) },
        ).also { portraitStore = it }

    @Synchronized fun localMemoryProvider(): LocalPortraitMemoryProvider =
        localProvider ?: LocalPortraitMemoryProvider(portraitStore()).also { localProvider = it }

    @Synchronized fun mistakeBackend(): EncryptedMistakeBackend =
        mistakeBackend ?: EncryptedMistakeBackend(File(app.filesDir, "memory/mistakes.bin"), KeystoreKeyCipher(KEY_ALIAS)).also {
            mistakeBackend = it
        }

    @Synchronized fun mistakeLedgerStore(): MistakeLedgerStore =
        mistakeLedgerStore ?: MistakeLedgerStore(
            persistence = mistakeBackend(),
            clock = System::currentTimeMillis,
            ids = { UUID.randomUUID().toString().take(8) },
        ).also { mistakeLedgerStore = it }

    /** L2 App/界面经验记忆存储（按 packageName 索引）。 */
    @Synchronized fun appExperienceStore(): com.wangzan101.mika.core.learn.memory.AppExperienceStore =
        appExperienceStore ?: com.wangzan101.mika.core.learn.memory.AppExperienceStore(
            File(app.filesDir, "memory/l2_app_experiences.json"),
        ).also { appExperienceStore = it }

    /** L3 跨 App 通用长期记忆存储（默认空初始化，零业务硬编码）。 */
    @Synchronized fun genericFactMemoryStore(): com.wangzan101.mika.core.learn.memory.GenericFactMemoryStore =
        genericFactStore ?: com.wangzan101.mika.core.learn.memory.GenericFactMemoryStore(
            File(app.filesDir, "memory/l3_generic_facts.json"),
        ).also { genericFactStore = it }

    /** 新任务开局按场景/关键词召回最相关的最多 2–3 条错题（软参考，非硬性规则）。 */
    fun retrieveMistakesForTask(goal: String, appHints: List<String> = emptyList()): Pair<List<String>, String?> {
        if (!settings().switches.value.useMemory) return emptyList<String>() to null
        val store = mistakeLedgerStore()
        val picked = store.retrieveRelevant(goal, appHints, MistakeLedgerStore.MAX_INJECT_COUNT)
        if (picked.isEmpty()) return emptyList<String>() to null
        val text = store.renderSoftReferenceLines(picked).takeIf { it.isNotBlank() }
        return picked.map { it.id } to text
    }

    /** 任务结束后台异步复盘记录错题，或对被自由探索证明已过时的旧错题做自然降权淘汰。 */
    fun scheduleMistakeReview(input: MistakeReviewInput) {
        if (!settings().switches.value.useMemory) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                val res = MistakeDistiller.reviewAndRecord(input, mistakeLedgerStore())
                val (added, detail) = when (res) {
                    is com.wangzan101.mika.core.learn.memory.MistakeMutationResult.Applied -> 1 to "记录 1 条错题经验"
                    is com.wangzan101.mika.core.learn.memory.MistakeMutationResult.Rejected -> 0 to res.detail
                    null -> 0 to if (input.injectedMistakeIds.isNotEmpty() && input.succeeded) "已降权旧错题" else "本次无新错题"
                }
                android.util.Log.i("MikaMemory", "mistake async review: $detail")
                recordMistakeStatus(
                    DistillStatusRecord(
                        atMs = System.currentTimeMillis(),
                        source = "task",
                        ok = res !is com.wangzan101.mika.core.learn.memory.MistakeMutationResult.Rejected,
                        addedCore = added,
                        detail = detail,
                    ),
                )
            }.onFailure { t ->
                val msg = t.message ?: t::class.simpleName ?: "unknown_error"
                android.util.Log.w("MikaMemory", "mistake async review skipped: $msg", t)
                recordMistakeStatus(
                    DistillStatusRecord(
                        atMs = System.currentTimeMillis(),
                        source = "task",
                        ok = false,
                        detail = msg,
                    ),
                )
            }
        }
    }

    private fun mem0KeyFile() = File(app.filesDir, "memory/mem0-key.bin")

    @Synchronized fun mem0ApiKey(): String {
        val f = mem0KeyFile()
        if (!f.isFile) return ""
        return runCatching { KeystoreKeyCipher(KEY_ALIAS).decrypt(f.readBytes()).toString(Charsets.UTF_8) }.getOrDefault("")
    }

    @Synchronized fun saveMem0ApiKey(secret: String) {
        val f = mem0KeyFile()
        val trimmed = secret.trim()
        if (trimmed.isEmpty()) {
            runCatching { f.delete() }
            return
        }
        f.parentFile?.mkdirs()
        runCatching {
            AtomicFiles.write(f, KeystoreKeyCipher(KEY_ALIAS).encrypt(trimmed.toByteArray(Charsets.UTF_8)), durable = false)
        }
    }

    fun activeMemoryProvider(): MemoryProvider {
        val sw = settings().switches.value
        val local = localMemoryProvider()
        return if (MemoryProviderKind.fromWire(sw.memoryProviderKind) == MemoryProviderKind.Mem0Rest && sw.mem0Endpoint.isNotBlank()) {
            Mem0RestMemoryProvider(
                endpointUrl = sw.mem0Endpoint,
                apiKey = ::mem0ApiKey,
                userId = { sw.mem0UserId.ifBlank { "default" } },
                localCache = portraitStore(),
            )
        } else {
            local
        }
    }

    /** 仅当开启记忆与用户肖像时返回固定无时间戳的核心肖像，用于 Prompt Cache 前缀稳定注入。 */
    fun portraitPromptText(): String? {
        val sw = settings().switches.value
        if (!sw.useMemory || !sw.portraitEnabled) return null
        return portraitStore().renderCorePortrait().takeIf { it.isNotBlank() }
    }

    /** 后台预加载肖像密文库，确保后续内存读取零阻塞。 */
    fun warmPortraitAsync() {
        scope.launch(Dispatchers.IO) {
            runCatching { portraitStore() }
        }
    }

    /** 无磁盘/加解密阻塞的内存只读快照；若肖像尚未初始化则安全返回 null。 */
    fun livePortraitPromptTextOrNull(): String? {
        val sw = settings().switches.value
        if (!sw.useMemory || !sw.portraitEnabled) return null
        return portraitStore?.renderCorePortrait()?.takeIf { it.isNotBlank() }
    }

    /**
     * 实时增量触发用户肖像提炼（零热路径延迟 + 显式指令立即提炼 + 每 3 轮或空闲 4s 增量触发 + 去重）。
     */
    fun schedulePortraitDistill(
        conversationId: String,
        userUtterances: List<String>,
        finalSummary: String,
        model: ChatModel?,
        immediate: Boolean = false,
        source: String = "task",
    ) {
        if (userUtterances.none { it.isNotBlank() }) return
        val sw = settings().switches.value
        if (!sw.useMemory || !sw.portraitEnabled || !sw.portraitAutoLearn) return
        val key = conversationId.ifBlank { "default" }
        val plan = portraitTracker.recordTurn(key, userUtterances, finalSummary, immediate = immediate)
        if (plan.kind == PortraitTriggerKind.None) return
        distillJobs.remove(key)?.cancel()
        val job = scope.launch(Dispatchers.IO) {
            delay(plan.debounceMs)
            runCatching {
                val provider = activeMemoryProvider()
                val report = if (model != null) {
                    PortraitDistiller(model).distillDetailed(
                        userUtterances = plan.utterances,
                        finalSummary = plan.summary,
                        provider = provider,
                        fallbackOnError = true,
                    )
                } else {
                    val fallbackOps = PortraitDistiller.extractExplicitFallbackOps(plan.utterances)
                    if (fallbackOps.isNotEmpty()) {
                        com.wangzan101.mika.core.learn.memory.PortraitDistillReport(
                            summary = provider.applyOps(fallbackOps),
                            usedLocalFallback = true,
                            error = "未配置模型，已本地规则提取显式偏好",
                            attempted = true,
                        )
                    } else {
                        com.wangzan101.mika.core.learn.memory.PortraitDistillReport(
                            error = "未配置可用模型",
                            attempted = true,
                        )
                    }
                }
                val s = report.summary
                val changed = s.addedCore + s.addedCandidate + s.promoted + s.updated + s.deleted
                if (report.error == null || report.usedLocalFallback || changed > 0) {
                    portraitTracker.markDistilled(key, plan.fingerprint)
                }
                val ok = report.error == null || report.usedLocalFallback
                val detailText = when {
                    changed > 0 && report.usedLocalFallback -> "规则兜底写入：核心+${s.addedCore} 候选+${s.addedCandidate} 晋升+${s.promoted}"
                    changed > 0 -> "核心+${s.addedCore} 候选+${s.addedCandidate} 晋升+${s.promoted} 更新+${s.updated}"
                    !ok -> report.error ?: "提炼失败"
                    else -> "无新增（当前会话未发现新的长期偏好）"
                }
                android.util.Log.i("MikaMemory", "portrait distill ($source, kind=${plan.kind}): ok=$ok $detailText")
                recordPortraitStatus(
                    DistillStatusRecord(
                        atMs = System.currentTimeMillis(),
                        source = source,
                        ok = ok,
                        addedCore = s.addedCore + s.promoted,
                        addedCandidate = s.addedCandidate,
                        updated = s.updated,
                        deleted = s.deleted,
                        fallback = report.usedLocalFallback,
                        detail = detailText,
                    ),
                )
            }.onFailure { t ->
                if (t is kotlinx.coroutines.CancellationException) throw t
                val msg = t.message ?: t::class.simpleName ?: "unknown_error"
                android.util.Log.w("MikaMemory", "portrait async distill failed: $msg", t)
                recordPortraitStatus(
                    DistillStatusRecord(
                        atMs = System.currentTimeMillis(),
                        source = source,
                        ok = false,
                        detail = msg,
                    ),
                )
            }
        }
        distillJobs[key] = job
    }

    /** 对话进行中用户发送显式长期偏好/禁忌（如「记住/以后都/不要再…」）时立即异步提炼，下一轮或下一步即可热生效。 */
    fun onExplicitUtteranceObserved(
        conversationId: String,
        utterance: String,
        model: ChatModel?,
    ) {
        val cleaned = utterance.trim()
        if (cleaned.isEmpty()) return
        if (!com.wangzan101.mika.core.learn.memory.PortraitTriggerPolicy.containsExplicitCommand(cleaned)) return
        schedulePortraitDistill(
            conversationId = conversationId,
            userUtterances = listOf(cleaned),
            finalSummary = "",
            model = model,
            immediate = true,
            source = "explicit",
        )
    }

    /** 「全部清除」:记忆、另存的坏文件、个人技能与草稿都删掉,并重建记忆密钥;对话里的记忆提示也去掉。 */
    @Synchronized fun wipeAll() {
        store().clearAll()
        file().wipe()
        taskMemory().clearAll()
        taskMemoryFile().wipe()
        taskDatabase.clearLearnedData()
        portraitStore().clearAll()
        portraitTracker.clearAll()
        mistakeLedgerStore().clearAll()
        mistakeBackend().wipe()
        appExperienceStore().clear()
        genericFactMemoryStore().clear()
        _lastPortraitDistillStatus.value = null
        _lastMistakeReviewStatus.value = null
        runCatching { portraitStatusFile.delete() }
        runCatching { mistakeStatusFile.delete() }
        runCatching { mem0KeyFile().delete() }
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(KEY_ALIAS) }
        File(app.filesDir, "skills").deleteRecursively()
        File(app.filesDir, "knowledge/app-drafts").deleteRecursively()
        File(app.filesDir, "knowledge/apps").deleteRecursively()
        stripMemory(null)
        _notes.update { m -> m.mapValues { (_, n) -> n.copy(skillNotes = emptyList()) } }
    }

    /** 删掉了这些记忆([ids] 为 null = 全部):结果卡片和对话文件里不再提它们。 */
    fun stripMemory(ids: Set<String>?) {
        fun keep(id: String) = ids != null && id !in ids
        _notes.update { m -> m.mapValues { (_, n) -> n.copy(memoryNotes = n.memoryNotes.filter { keep(it.memoryId) }, usedMemory = n.usedMemory.filter(::keep)) } }
        runCatching { ConversationStore.shared(app).stripMemory(ids) }
    }

    /** 给出进程里那一份的 Application。 */
    interface Owner {
        val memory: MemoryRuntime
    }

    companion object {
        const val KEY_ALIAS = "mika-memory"
        private val RESOURCE_ID = Regex("[A-Za-z0-9_.]+:id/[A-Za-z0-9_]+")

        fun of(context: Context): MemoryRuntime = (context.applicationContext as? Owner)?.memory
            ?: error("the Application (${context.applicationContext.javaClass.name}) must implement MemoryRuntime.Owner to give the memory runtime")
    }
}
