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
import java.io.File
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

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
    private var localProvider: LocalPortraitMemoryProvider? = null
    private val distillJobs = ConcurrentHashMap<String, Job>()
    private val portraitTracker = PortraitSessionTriggerTracker()

    /** 任务收尾后的学习在这里跑:不随服务退出而取消。 */
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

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
                MistakeDistiller.reviewAndRecord(input, mistakeLedgerStore())
            }.onFailure { t ->
                android.util.Log.w("MikaMemory", "mistake async review skipped: ${t.message}")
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
     * 实时增量触发用户肖像提炼（零热路径延迟 + 显式指令立即提炼 + 每 4 轮或空闲 20s 增量触发 + 去重）。
     */
    fun schedulePortraitDistill(
        conversationId: String,
        userUtterances: List<String>,
        finalSummary: String,
        model: ChatModel?,
    ) {
        if (model == null || userUtterances.none { it.isNotBlank() }) return
        val sw = settings().switches.value
        if (!sw.useMemory || !sw.portraitEnabled || !sw.portraitAutoLearn) return
        val key = conversationId.ifBlank { "default" }
        val plan = portraitTracker.recordTurn(key, userUtterances, finalSummary)
        if (plan.kind == PortraitTriggerKind.None) return
        distillJobs.remove(key)?.cancel()
        val job = scope.launch(Dispatchers.IO) {
            delay(plan.debounceMs)
            runCatching {
                val provider = activeMemoryProvider()
                PortraitDistiller(model).distill(plan.utterances, plan.summary, provider)
                portraitTracker.markDistilled(key, plan.fingerprint)
            }.onFailure { t ->
                android.util.Log.w("MikaMemory", "portrait async distill skipped: ${t.message}")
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
        )
    }

    /** 「全部清除」:记忆、另存的坏文件、个人技能与草稿都删掉,并重建记忆密钥;对话里的记忆提示也去掉。 */
    @Synchronized fun wipeAll() {
        store().clearAll()
        file().wipe()
        taskMemory().clearAll()
        taskMemoryFile().wipe()
        portraitStore().clearAll()
        portraitTracker.clearAll()
        mistakeLedgerStore().clearAll()
        mistakeBackend().wipe()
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

        fun of(context: Context): MemoryRuntime = (context.applicationContext as? Owner)?.memory
            ?: error("the Application (${context.applicationContext.javaClass.name}) must implement MemoryRuntime.Owner to give the memory runtime")
    }
}
