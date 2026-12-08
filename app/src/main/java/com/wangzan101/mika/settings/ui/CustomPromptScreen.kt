package com.wangzan101.mika.settings.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.settings.CustomPromptPreset
import com.wangzan101.mika.settings.CustomPromptSaveResult
import com.wangzan101.mika.settings.CustomPromptStore
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.FooterNote
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.GroupLabel
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.MikaTextField
import com.wangzan101.mika.ui.components.PageScaffold
import com.wangzan101.mika.ui.components.RowActions
import com.wangzan101.mika.ui.components.SegmentedControl
import com.wangzan101.mika.ui.components.keepsKeyboard
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaShapes
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType

/**
 * 设置 › 「自定义提示词」：
 * - 上方展示只读核心协议锁定声明（不可被自定义内容覆盖）；
 * - 下方支持 3 套预设模板（平衡通用 / 深度自由探索 / 严谨保守）、自由多行编辑与一键恢复默认；
 * - 保存后立即持久化，下一轮会话即刻生效。
 */
@Composable
fun CustomPromptScreen(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val app = context.applicationContext as? MikaApp ?: return
    val store = remember { app.customPrompt }
    val focusManager = LocalFocusManager.current
    val cfg by store.config.collectAsState()
    val c = MikaTheme.colors

    var draftText by remember { mutableStateOf(store.effectivePromptText()) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var feedbackIsError by remember { mutableStateOf(false) }
    val presets = CustomPromptPreset.entries
    val selectedPresetIdx = presets.indexOfFirst { it.text.trim() == draftText.trim() }.coerceAtLeast(-1)

    PageScaffold(stringResource(R.string.custom_prompt_title), onBack) {
        feedback?.let { msg ->
            GroupCard {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        msg,
                        Modifier.weight(1f).testTag("custom-prompt-feedback"),
                        style = MikaType.Caption,
                        color = if (feedbackIsError) c.bad else c.ink,
                    )
                    Text(
                        "知道了",
                        Modifier
                            .clip(MikaShapes.Pill)
                            .clickable { feedback = null }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        style = MikaType.Caption.copy(fontWeight = FontWeight.SemiBold),
                        color = c.accent,
                    )
                }
            }
        }

        GroupLabel("只读内核安全协议（已锁定）")
        GroupCard {
            ListRow(
                icon = MikaIcons.Lock,
                title = "核心安全红线不可覆盖",
                subtitle = "工具调用格式、真实观察取证、付款/删除/外发等高危确认门禁，以及任务漏项防虚假完成铁律由系统锁定；此处编辑仅影响 AI 行为风格与自由探索偏好。",
                first = true,
            )
        }

        GroupLabel("一键预设模板")
        GroupCard {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SegmentedControl(
                    options = presets.map {
                        when (it) {
                            CustomPromptPreset.Balanced -> "平衡通用"
                            CustomPromptPreset.DeepExplore -> "深度探索"
                            CustomPromptPreset.StrictConservative -> "严谨保守"
                        }
                    },
                    selected = selectedPresetIdx,
                    onSelect = { idx ->
                        if (idx == selectedPresetIdx) return@SegmentedControl
                        val picked = presets[idx]
                        store.selectPreset(picked)
                        draftText = picked.text
                        feedbackIsError = false
                        feedback = "已切换为「${picked.displayName}」，下一轮对话生效"
                        focusManager.clearFocus()
                    },
                )
                val desc = if (selectedPresetIdx >= 0) presets[selectedPresetIdx].summary else "当前使用自定义探索与风格提示词"
                Text(desc, style = MikaType.Caption, color = c.ink3)
            }
        }

        val overLimit = draftText.trim().length > CustomPromptStore.MAX_CUSTOM_PROMPT_CHARS
        GroupLabel("自定义行为风格与探索偏好（${draftText.length} / ${CustomPromptStore.MAX_CUSTOM_PROMPT_CHARS} 字）")
        GroupCard {
            // 将整个编辑与按钮区标为 keepsKeyboard，避免点击「保存设置」时根级 KeyboardDismissArea 提前收起键盘触发列表位移误触预设
            Column(
                Modifier
                    .fillMaxWidth()
                    .keepsKeyboard()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                MikaTextField(
                    value = draftText,
                    onValueChange = { draftText = it.take(CustomPromptStore.MAX_CUSTOM_PROMPT_CHARS * 2) },
                    label = { Text("输入希望 AI 遵守的探索策略或回答偏好") },
                    singleLine = false,
                    minLines = 6,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom-prompt-editor"),
                )
                if (overLimit) {
                    Text(
                        "已超出字数上限 ${draftText.trim().length - CustomPromptStore.MAX_CUSTOM_PROMPT_CHARS} 字，请精简后再保存",
                        style = MikaType.Caption,
                        color = c.bad,
                    )
                }
                RowActions {
                    MikaButton(
                        "保存设置",
                        onClick = {
                            when (val res = store.saveCustomText(draftText)) {
                                is CustomPromptSaveResult.Saved -> {
                                    draftText = res.config.customText
                                    feedbackIsError = false
                                    feedback = "自定义提示词已保存，下一轮对话生效"
                                    focusManager.clearFocus()
                                }
                                is CustomPromptSaveResult.Rejected -> {
                                    feedbackIsError = true
                                    feedback = res.reason
                                }
                            }
                        },
                        modifier = Modifier.testTag("custom-prompt-save"),
                        size = ButtonSize.Small,
                    )
                    MikaButton(
                        "一键恢复默认",
                        onClick = {
                            store.resetToDefault()
                            draftText = store.effectivePromptText()
                            feedbackIsError = false
                            feedback = "已恢复默认「平衡通用」模板"
                            focusManager.clearFocus()
                        },
                        modifier = Modifier.testTag("custom-prompt-reset"),
                        kind = ButtonKind.Tonal,
                        size = ButtonSize.Small,
                    )
                }
            }
        }
        FooterNote(
            "提示：当前已生效字数 ${cfg.customText.length} 字（${if (cfg.activePreset != null) cfg.activePreset!!.displayName else "自定义模式"}）；自定义提示词独立保存在本机设置目录，位于系统提示词固定前缀之后，兼顾灵活性与 Prompt Cache 命中率。",
        )
    }
}
