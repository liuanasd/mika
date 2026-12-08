package com.wangzan101.mika.settings

import com.wangzan101.mika.core.learn.memory.SensitiveFilter
import com.wangzan101.mika.core.workspace.AtomicFiles
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

enum class CustomPromptPreset(
    val id: String,
    val displayName: String,
    val summary: String,
    val text: String,
) {
    Balanced(
        id = "balanced",
        displayName = "平衡通用（默认）",
        summary = "兼顾执行效率与适度自由探索，遇到障碍灵活切换入口",
        text = "在明确目标后自主选择最合适的工具与路径完成任务；遇到异常、弹窗或界面变化时结合实际屏幕动态调整策略，简洁客观地向用户反馈已达成与未完成情况。",
    ),
    DeepExplore(
        id = "deep_explore",
        displayName = "深度自由探索",
        summary = "积极遍历多个页签、红点入口与隐藏路径，穷尽免费/无风险路径再收尾",
        text = "优先充分探索应用内的各个页签、红点提醒、邮箱、任务列表与子入口；遇到阻塞或按钮无响应时主动返回上级、使用搜索框或尝试端侧 OCR/SoM 坐标定位等多策略突破，尽量把用户目标涉及的可行内容全部处理完毕后再汇报（严禁绕过不可逆付款/删除/外发确认）。",
    ),
    StrictConservative(
        id = "strict_conservative",
        displayName = "严谨保守",
        summary = "最小化操作副作用，关键变更前反复核对当前状态并谨慎执行",
        text = "每步操作后仔细核对屏幕或命令结果是否与预期一致；对任何可能修改个人数据、对外发送或影响系统设置的操作保持高度克制，如有歧义先向用户确认，绝不臆测或扩大改动范围。",
    );

    companion object {
        fun fromId(id: String?): CustomPromptPreset? =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) }
    }
}

@Serializable
data class CustomPromptConfig(
    val presetId: String = CustomPromptPreset.Balanced.id,
    val customText: String = CustomPromptPreset.Balanced.text,
) {
    val activePreset: CustomPromptPreset?
        get() = CustomPromptPreset.fromId(presetId)?.takeIf { it.text.trim() == customText.trim() }

    val enabled: Boolean
        get() = customText.isNotBlank()

    val modeLabel: String
        get() = activePreset?.id ?: if (customText.isNotBlank()) CustomPromptStore.CUSTOM_PRESET_ID else "off"
}

sealed interface CustomPromptSaveResult {
    data class Saved(val config: CustomPromptConfig) : CustomPromptSaveResult
    data class Rejected(val reason: String) : CustomPromptSaveResult
}

/**
 * 软件内「自定义提示词」持久化存储（原子写 JSON；保存后下一轮会话立即生效）。
 * 仅覆盖 System Prompt 中的「用户自定义提示词层」，无法修改锁定只读内核协议与安全红线。
 */
class CustomPromptStore(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val _config = MutableStateFlow(read())
    val config: StateFlow<CustomPromptConfig> = _config.asStateFlow()

    @Synchronized
    fun selectPreset(preset: CustomPromptPreset) {
        save(CustomPromptConfig(presetId = preset.id, customText = preset.text))
    }

    @Synchronized
    fun saveCustomText(rawText: String): CustomPromptSaveResult {
        val trimmed = rawText.trim()
        if (trimmed.length > MAX_CUSTOM_PROMPT_CHARS) {
            return CustomPromptSaveResult.Rejected(
                "自定义提示词超过上限（当前 ${trimmed.length} / $MAX_CUSTOM_PROMPT_CHARS 字），请精简后再保存",
            )
        }
        if (trimmed.isNotEmpty() && SensitiveFilter.hitPortrait(trimmed) != null) {
            return CustomPromptSaveResult.Rejected(
                "检测到疑似敏感信息（如 API Key、密码、手机号或卡号），已拦截保存，请移除敏感内容后重试",
            )
        }
        val matched = CustomPromptPreset.entries.firstOrNull { it.text.trim() == trimmed }
        val next = CustomPromptConfig(
            presetId = matched?.id ?: CUSTOM_PRESET_ID,
            customText = trimmed,
        )
        save(next)
        return CustomPromptSaveResult.Saved(next)
    }

    @Synchronized
    fun resetToDefault() {
        selectPreset(CustomPromptPreset.Balanced)
    }

    fun effectivePromptText(): String = _config.value.customText.trim()

    private fun save(next: CustomPromptConfig) {
        file.parentFile?.mkdirs()
        val encoded = json.encodeToString(CustomPromptConfig.serializer(), next).toByteArray(Charsets.UTF_8)
        AtomicFiles.write(file, encoded, durable = false)
        _config.value = next
    }

    private fun read(): CustomPromptConfig {
        if (!file.isFile) return CustomPromptConfig()
        return runCatching {
            val loaded = json.decodeFromString(CustomPromptConfig.serializer(), file.readText())
            loaded.copy(customText = loaded.customText.trim().take(MAX_CUSTOM_PROMPT_CHARS))
        }.getOrDefault(CustomPromptConfig())
    }

    companion object {
        const val CUSTOM_PRESET_ID = "custom"
        const val MAX_CUSTOM_PROMPT_CHARS = 1200
    }
}
