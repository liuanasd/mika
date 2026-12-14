package com.wangzan101.mika.core.tool

import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.prompt.Prompts
import java.util.IdentityHashMap

/** A shared local gate is the complete availability and offer predicate.
 * Only one catalogue snapshot may share the result, never another attempt. */
internal abstract class LiveGatedTool(val gate: () -> Boolean) : AgentTool {
    fun ready(): Boolean = runCatching { gate() }.getOrDefault(false)
    final override fun available(ctx: ToolContext): Boolean = ready()
    final override fun offered(ctx: ToolContext): Boolean = available(ctx)
}

/**
 * 本任务的工具:[all] 是各能力与核心可能提供的全部工具(按发给模型的顺序),本任务能调用的按配置筛过。
 * 每次调用按名字找到工具再执行,分发器不认识具体工具。[groupOf] 给出工具所属的组(见 [ToolGroups];一直都在为 null)。
 */
internal class ToolRegistry(
    private val ctx: ToolContext,
    private val all: List<AgentTool>,
    private val groupOf: (AgentTool) -> String? = { null },
    private val dynamicCapabilities: Set<String> = emptySet(),
    private val canonicalNative: (String) -> AgentTool?,
) {
    private val declared: Map<String, AgentTool> = all.associateBy { it.name }
    private fun dynamic(tool: AgentTool) = tool is LiveGatedTool || tool.capability in dynamicCapabilities
    private val tools: Map<String, AgentTool> = all.filter { !dynamic(it) && it.available(ctx) }.associateBy { it.name }

    init {
        check(declared.size == all.size) { "duplicate tool names" }
    }

    operator fun get(name: String): AgentTool? = declared[name]?.let { tool ->
        if (dynamic(tool)) tool.takeIf { it.available(ctx) } else tools[name]
    }

    /**
     * B03.3a: identity + strict raw argument shape only. The canonical objects are the
     * compiled PhoneGroup instances, not registry declarations or model-supplied metadata.
     * A match is a candidate, never REVIEWED_NATIVE or an execution permit by itself.
     */
    fun nativeCandidate(name: String, rawArguments: String): NativeToolArguments.Kind? {
        val kind = NativeToolArguments.Kind.values().singleOrNull { it.wireName == name } ?: return null
        val canonical = canonicalNative(kind.wireName)
        val actual = this[name] ?: return null
        return kind.takeIf { NativeToolArguments.bound(it, canonical, actual, rawArguments) }
    }

    fun pinnedSettingsLink(rawArguments: String): Boolean {
        val actual = this["phone_open_link"] ?: return false
        return actual === canonicalNative("phone_open_link") && NativeToolArguments.pinnedSettingsLink(rawArguments)
    }

    /** 按名字查工具的声明(风险、判定目标……),本任务没提供的也查得到;不认识的为 null。 */
    fun declared(name: String): AgentTool? = declared[name]

    private data class RegisteredSlot(val tool: AgentTool, val slot: ToolGroups.Slot)

    /**
     * 普通工具第一次取目录时冻结定义;动态能力也冻结不可变的定义文本,但每次按当前端口过滤。
     * 入口的短说明在 prompts/entries/<工具名>.md,参数和全文一样。
     */
    private val frozen: List<RegisteredSlot> by lazy {
        all.filter { dynamic(it) || tools.containsKey(it.name) }
            .filter { dynamic(it) || it.offered(ctx) }
            .map { t ->
                val d = t.def(ctx)
                RegisteredSlot(t, ToolGroups.Slot(
                    d.spec(),
                    t.entry?.let { ToolDef(d.name, Prompts.entry(d.name), d.props, d.required).spec() },
                    groupOf(t),
                ))
            }
    }

    private class OfferChecks {
        private val results = IdentityHashMap<() -> Boolean, Boolean>()
        fun ready(tool: LiveGatedTool) = results.getOrPut(tool.gate) { tool.ready() }
    }

    private fun currentSlots(deferLive: Boolean = false): List<ToolGroups.Slot> {
        val checks = OfferChecks()
        return frozen.filter { (tool, _) ->
            when {
                tool is LiveGatedTool -> deferLive || checks.ready(tool)
                !dynamic(tool) -> true
                else -> tool.available(ctx) && tool.offered(ctx)
            }
        }.map { it.slot }
    }

    /** Start from this request's policy-filtered, uncompressed definitions
     * on every attempt, never from a previous availability result. A name or
     * even a structurally identical copy cannot stand in for an admitted slot. */
    private val liveTools = all.filterIsInstance<LiveGatedTool>().associateBy { it.name }
    private val liveSlots by lazy {
        frozen.filter { it.tool is LiveGatedTool }.associate { it.tool.name to it.slot }
    }
    fun retainLive(specs: List<ToolSpec>): List<ToolSpec> {
        if (liveTools.isEmpty()) return specs
        val checks = OfferChecks()
        return specs.filter { spec ->
            val tool = liveTools[spec.name] ?: return@filter true
            val slot = liveSlots[spec.name] ?: return@filter false
            (slot.full === spec || slot.entry === spec) && checks.ready(tool)
        }
    }

    /** 本任务此刻提供的全部工具(每组都展开、全文)。 */
    fun definitions(): List<ToolSpec> = currentSlots().map { it.full }

    /** Apply the exact group layout first. Only a previously admitted
     * LiveGatedTool can defer its transient check; this is NOT a wire offer. */
    fun requestSlots(expanded: Set<String>, extra: Map<String, List<ToolSpec>>): List<ToolSpec> =
        ToolGroups.layout(currentSlots(deferLive = true), expanded, extra)

    /** 组 [group] 里此刻有发给模型的入口工具。 */
    fun hasEntry(group: String): Boolean = currentSlots().any { it.group == group && it.entry != null }

    /** 组 [group] 里此刻发给模型的工具名(按登记的顺序)。 */
    fun members(group: String): List<String> = currentSlots().filter { it.group == group }.map { it.full.name }

    /** 能放进 do_steps 的工具名(本任务没提供的也列),按登记的顺序。 */
    fun batchable(): List<String> = declared.values.filter { it.batchable }.map { it.name }

    /** 「未知工具」的说明里列出的名字:此刻可用的那些(不动屏幕的一组看运行环境就绪,不列)。 */
    fun listedNames(): List<String> = all.filter { tool ->
        !tool.offScreen && if (dynamic(tool)) tool.available(ctx) else tools.containsKey(tool.name)
    }.map { it.name }
}
