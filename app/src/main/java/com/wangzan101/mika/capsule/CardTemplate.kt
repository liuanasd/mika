package com.wangzan101.mika.capsule

import com.wangzan101.mika.settings.RecommendedTask
import com.wangzan101.mika.settings.TaskTemplate

internal fun savedAction(task: RecommendedTask): SavedAction =
    if (task.fillIn && TaskTemplate.fields(task.prompt).isNotEmpty()) SavedAction.Fill else SavedAction.Send

/** Serialized slot names are kept for old preferences, not rendered by the task island. */
enum class LaunchEntry { AskScreen, Talk, Type, Favorites, NewChat, VoiceCall, Teach, OpenMika, Saved }

/** 点了一条常用任务:[Send] 直接发出,[Fill] 先在卡片里填好待填的空再发。 */
enum class SavedAction { Send, Fill }

/**
 * 卡片里填一条常用任务的空,规则和对话页的 TaskFillDialog 一样:[fields] 是提示词里的待填项,最多
 * [TaskTemplate.MAX_FIELDS] 个([tooMany] 时一项都不让发);[values] 和 [fields] 一一对应。
 * 每一项都填了(只有空格不算)才有 [text],就是填好的提示词,不会带着 `{{…}}` 发出去;否则为 null,发送键点不了。
 */
data class SavedFill(val task: RecommendedTask, val values: List<String> = List(shownFields(task).size) { "" }) {
    val fields: List<String> get() = shownFields(task)
    val tooMany: Boolean get() = TaskTemplate.fields(task.prompt).size > TaskTemplate.MAX_FIELDS
    val text: String? get() = TaskTemplate.render(task.prompt, fields.zip(values).toMap())

    fun with(index: Int, value: String): SavedFill = copy(values = values.toMutableList().also { it[index] = value })
}

private fun shownFields(task: RecommendedTask) = TaskTemplate.fields(task.prompt).take(TaskTemplate.MAX_FIELDS)

/** 固定四格里的一格:[entry] 是 [LaunchEntry.Saved] 时 [taskId] 是那条常用任务的编号,其余为 null。 */
data class LaunchSlot(val entry: LaunchEntry, val taskId: String? = null)

internal object SavedSlotFormat {
    /** 没设过、读不出时的四格:问这一屏、说话、打字、常用任务。 */
    val DEFAULT: List<LaunchSlot> = listOf(LaunchEntry.AskScreen, LaunchEntry.Talk, LaunchEntry.Type, LaunchEntry.Favorites).map { LaunchSlot(it) }

    private const val SLOTS = 4

    /** 读回存下的四格(格式见 [format]);读不出、不是四个、有重复时整份回 [DEFAULT],不拼半份。 */
    fun parse(raw: String?): List<LaunchSlot> {
        val slots = raw?.split(',')?.map { slot(it) ?: return DEFAULT } ?: return DEFAULT
        return if (slots.size == SLOTS && slots.distinct().size == SLOTS) slots else DEFAULT
    }

    /** 存成 `AskScreen,Talk,Type,Saved:<编号>`。 */
    fun format(slots: List<LaunchSlot>): String =
        slots.joinToString(",") { if (it.entry == LaunchEntry.Saved) "${it.entry.name}:${it.taskId}" else it.entry.name }

    private fun slot(token: String): LaunchSlot? {
        val name = token.substringBefore(':')
        val id = token.substringAfter(':', missingDelimiterValue = "")
        val entry = LaunchEntry.entries.firstOrNull { it.name == name } ?: return null
        return when {
            entry == LaunchEntry.Saved -> if (id.isBlank()) null else LaunchSlot(entry, id)
            ':' in token -> null
            else -> LaunchSlot(entry)
        }
    }
}
