package com.wangzan101.mika.settings

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * 「记忆与技能」的开关:[useMemory] 总开关(关 = 不检索、不注入、不提取、不提供记忆工具);
 * [autoRemember]「自动记住我说过的事」;[learnSkills]「从办成的任务里学技能」(默认开,学到的要用户收下才用)。
 */
data class MemorySwitches(
    val useMemory: Boolean = true,
    val autoRemember: Boolean = true,
    val learnSkills: Boolean = true,
    /** 任务结束时自动记一条跨会话摘要,供下次同类任务检索;关掉就既不记、也不提供检索工具。 */
    val rememberTasks: Boolean = true,
    /**
     * 「让 Mika 自己归纳着记」:用户让它记的时候,内容里有用户没亲口说过的具体值(它自己总结、推断出来的)也存,
     * 来源另标成 Mika 归纳的。默认关:只记用户亲口说的,别的不收。
     */
    val inferMemories: Boolean = false,
    /** 端侧用户肖像记忆总开关。 */
    val portraitEnabled: Boolean = true,
    /** 端侧用户肖像会话结束自动异步提炼开关。 */
    val portraitAutoLearn: Boolean = true,
    /** 记忆提供方扩展模式：`local`（端侧加密引擎）或 `mem0_rest`（Mem0 REST API）。 */
    val memoryProviderKind: String = "local",
    /** Mem0 REST 服务地址（仅在选择 mem0_rest 时生效；API Key 另存 Keystore 加密文件）。 */
    val mem0Endpoint: String = "",
    val mem0UserId: String = "default",
    /** 是否自动收录非高危学习成果为试用技能（默认开启，高危仍进待确认）。 */
    val autoApproveSkills: Boolean = true,
) {
    val taskMemoryEnabled: Boolean get() = useMemory && rememberTasks
}

/**
 * 开关存成一个小 JSON 文件;读不懂按默认值。
 * 旧版本存下的文件没有 [LEARN_DEFAULT_APPLIED]:那时「学技能」默认关,读的时候升级一次打开;之后一存就带上它,用户手动关掉就保持关闭。
 */
class MemorySettings(private val file: File) {
    private val _switches = MutableStateFlow(read())
    val switches: StateFlow<MemorySwitches> = _switches.asStateFlow()

    @Synchronized fun update(transform: (MemorySwitches) -> MemorySwitches) {
        val next = transform(_switches.value)
        file.parentFile?.mkdirs()
        file.writeText(buildJsonObject {
            put("useMemory", next.useMemory); put("autoRemember", next.autoRemember); put("learnSkills", next.learnSkills)
            put("rememberTasks", next.rememberTasks); put("inferMemories", next.inferMemories)
            put("portraitEnabled", next.portraitEnabled); put("portraitAutoLearn", next.portraitAutoLearn)
            put("autoApproveSkills", next.autoApproveSkills)
            put("memoryProviderKind", next.memoryProviderKind)
            put("mem0Endpoint", next.mem0Endpoint)
            put("mem0UserId", next.mem0UserId)
            put(LEARN_DEFAULT_APPLIED, true)
        }.toString())
        _switches.value = next
    }

    private fun read(): MemorySwitches {
        val o = runCatching { Json.parseToJsonElement(file.readText()) as? JsonObject }.getOrNull() ?: return MemorySwitches()
        fun b(k: String, d: Boolean) = (o[k] as? JsonPrimitive)?.booleanOrNull ?: d
        fun s(k: String, d: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: d
        val def = MemorySwitches()
        val upgraded = b(LEARN_DEFAULT_APPLIED, false)
        return MemorySwitches(
            useMemory = b("useMemory", def.useMemory),
            autoRemember = b("autoRemember", def.autoRemember),
            learnSkills = if (upgraded) b("learnSkills", def.learnSkills) else def.learnSkills,
            rememberTasks = b("rememberTasks", def.rememberTasks),
            inferMemories = b("inferMemories", def.inferMemories),
            portraitEnabled = b("portraitEnabled", def.portraitEnabled),
            portraitAutoLearn = b("portraitAutoLearn", def.portraitAutoLearn),
            autoApproveSkills = b("autoApproveSkills", def.autoApproveSkills),
            memoryProviderKind = s("memoryProviderKind", def.memoryProviderKind),
            mem0Endpoint = s("mem0Endpoint", def.mem0Endpoint),
            mem0UserId = s("mem0UserId", def.mem0UserId),
        )
    }

    private companion object {
        const val LEARN_DEFAULT_APPLIED = "learnDefaultApplied"
    }
}
