package com.wangzan101.mika.settings.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.core.learn.memory.BehaviorDocPolicy
import com.wangzan101.mika.core.learn.memory.BehaviorDocValidation
import com.wangzan101.mika.core.learn.memory.MemoryProviderKind
import com.wangzan101.mika.core.learn.memory.MistakeEntry
import com.wangzan101.mika.core.learn.memory.MistakeLedgerStore
import com.wangzan101.mika.core.learn.memory.MistakeMutationResult
import com.wangzan101.mika.core.learn.memory.PortraitCategory
import com.wangzan101.mika.core.learn.memory.PortraitEntry
import com.wangzan101.mika.core.learn.memory.PortraitMutationResult
import com.wangzan101.mika.core.learn.memory.UserPortraitStore
import com.wangzan101.mika.core.learn.replay.Route
import com.wangzan101.mika.skills.SqliteSkillStore
import com.wangzan101.mika.ui.components.ActionSheet
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.EmptyNote
import com.wangzan101.mika.ui.components.FooterNote
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.GroupLabel
import com.wangzan101.mika.ui.components.KeyboardDismissArea
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.MikaDialog
import com.wangzan101.mika.ui.components.MikaSwitch
import com.wangzan101.mika.ui.components.MikaTextField
import com.wangzan101.mika.ui.components.PageScaffold
import com.wangzan101.mika.ui.components.RowActions
import com.wangzan101.mika.ui.components.SegmentedControl
import com.wangzan101.mika.ui.components.SheetAction
import com.wangzan101.mika.ui.components.TileTone
import com.wangzan101.mika.ui.components.keepsKeyboard
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaShapes
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun formatDistillTime(ms: Long): String =
    SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(ms))

/**
 * 设置 › 「AI 肖像与记忆」可视化管理页：
 * - 展示当前核心肖像全文与字数占用（如 `218 / 500`）与 4 栏结构；
 * - 支持总开关、会话结束自动学习开关、查看/晋升候选记忆、手动新增/编辑（自动置 pinned=true）、删除单条、一键回滚上一版与一键清空；
 * - 预留 Mem0 REST 外部记忆扩展切换口，以及展示自动蒸馏沉淀技能（启用/停用/删除）。
 */
@Composable
fun PortraitMemoryScreen(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val app = context.applicationContext as? MikaApp ?: return
    val runtime = app.memory
    val scope = rememberCoroutineScope()
    val c = MikaTheme.colors

    var storeReady by remember { mutableStateOf<UserPortraitStore?>(null) }
    var mistakeStoreReady by remember { mutableStateOf<MistakeLedgerStore?>(null) }
    var activeTab by remember { mutableIntStateOf(1) }
    var mem0KeyDraft by remember { mutableStateOf("") }
    var distilledSkills by remember { mutableStateOf<List<Route>>(emptyList()) }
    var skillsTick by remember { mutableIntStateOf(0) }
    var feedbackBanner by remember { mutableStateOf<String?>(null) }
    var editingEntry by remember { mutableStateOf<PortraitEntry?>(null) }
    var addingNew by remember { mutableStateOf(false) }
    var selectedEntryAction by remember { mutableStateOf<PortraitEntry?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var editingMistake by remember { mutableStateOf<MistakeEntry?>(null) }
    var addingMistake by remember { mutableStateOf(false) }
    var selectedMistakeAction by remember { mutableStateOf<MistakeEntry?>(null) }
    var confirmClearMistakes by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            val st = runtime.portraitStore()
            val ms = runtime.mistakeLedgerStore()
            val key = runtime.mem0ApiKey()
            val skills = runCatching { SqliteSkillStore.shared(context).all() }.getOrDefault(emptyList())
            storeReady = st
            mistakeStoreReady = ms
            mem0KeyDraft = key
            distilledSkills = skills
        }
    }

    LaunchedEffect(skillsTick) {
        if (skillsTick > 0) {
            distilledSkills = withContext(Dispatchers.IO) {
                runCatching { SqliteSkillStore.shared(context).all() }.getOrDefault(emptyList())
            }
        }
    }

    val settings = remember { runtime.settings() }
    val switches by settings.switches.collectAsState()
    val store = storeReady
    val portraitState = store?.state?.collectAsState()?.value
    val mistakeStore = mistakeStoreReady
    val mistakeState = mistakeStore?.state?.collectAsState()?.value
    val behaviorContent by app.behaviorDoc.content.collectAsState()
    val lastDistill by runtime.lastPortraitDistillStatus.collectAsState()
    val lastMistakeReview by runtime.lastMistakeReviewStatus.collectAsState()

    PageScaffold(stringResource(R.string.portrait_memory_title), onBack) {
        GroupCard {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                SegmentedControl(
                    options = listOf("行为标准", "用户肖像", "错题本"),
                    selected = activeTab,
                    onSelect = { activeTab = it },
                )
            }
        }
        feedbackBanner?.let { msg ->
            GroupCard {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(msg, Modifier.weight(1f), style = MikaType.Caption, color = c.ink)
                    Text(
                        "知道了",
                        Modifier
                            .clip(MikaShapes.Pill)
                            .clickable { feedbackBanner = null }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        style = MikaType.Caption.copy(fontWeight = FontWeight.SemiBold),
                        color = c.accent,
                    )
                }
            }
        }

        if (activeTab == 0) {
            BehaviorDocTabContent(
                content = behaviorContent,
                onSave = { raw ->
                    when (val res = app.behaviorDoc.save(raw)) {
                        is BehaviorDocValidation.Valid -> feedbackBanner = "已保存 docs/BEHAVIOR.md（下一轮会话立即生效）"
                        is BehaviorDocValidation.Invalid -> feedbackBanner = res.reason
                    }
                },
                onReset = {
                    app.behaviorDoc.resetToDefault()
                    feedbackBanner = "已恢复默认 BEHAVIOR.md 行为标准文档"
                },
            )
        } else if (activeTab == 1) {
        GroupLabel("记忆与学习控制")
        GroupCard {
            val portraitTitle = "启用用户肖像记忆"
            ListRow(
                MikaIcons.Spark,
                portraitTitle,
                subtitle = "开启后在新会话 System Prompt 固定位置注入核心肖像，保证前缀命中 Prompt Cache",
                first = true,
            ) {
                MikaSwitch(switches.portraitEnabled, { on -> settings.update { it.copy(portraitEnabled = on) } })
            }
            ListRow(
                MikaIcons.Heart,
                "会话结束自动提炼",
                subtitle = "仅摘取用户原话与结果摘要在后台异步增量更新（ADD/UPDATE/DELETE/NOOP），不阻塞对话",
            ) {
                MikaSwitch(switches.portraitAutoLearn, { on -> settings.update { it.copy(portraitAutoLearn = on) } })
            }
        }

        if (store != null && portraitState != null) {
            val renderedText = remember(portraitState) { store.renderCorePortrait(portraitState.coreEntries) }
            val usedChars = renderedText.length
            val maxChars = store.maxCoreChars
            val ratio = (usedChars.toFloat() / maxChars.toFloat()).coerceIn(0f, 1f)
            val gaugeColor = when {
                usedChars >= maxChars - 20 -> c.bad
                usedChars >= maxChars - 100 -> c.warn
                else -> c.ok
            }

            GroupLabel("核心肖像概览")
            GroupCard {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "当前占用字数（硬封顶 $maxChars 字）",
                            Modifier.weight(1f),
                            style = MikaType.BodyStrong,
                            color = c.ink,
                        )
                        Text(
                            "$usedChars / $maxChars",
                            Modifier.testTag("portrait-char-counter"),
                            style = MikaType.BodyStrong,
                            color = gaugeColor,
                        )
                    }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(c.neutralSoft),
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth(ratio.coerceAtLeast(if (usedChars > 0) 0.03f else 0f))
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(gaugeColor),
                        )
                    }
                    val distillStatusText = remember(lastDistill) {
                        val rec = lastDistill
                        when {
                            rec == null -> "最近提炼：尚未触发"
                            !rec.ok -> "最近提炼失败（${formatDistillTime(rec.atMs)}）：${rec.detail}"
                            else -> "最近提炼：${formatDistillTime(rec.atMs)} · ${rec.detail}"
                        }
                    }
                    Text(
                        distillStatusText,
                        Modifier.testTag("portrait-distill-status"),
                        style = MikaType.Caption,
                        color = if (lastDistill?.ok == false) c.bad else c.ink3,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (renderedText.isBlank()) {
                        Text(
                            "暂无核心肖像条目。你可以手动添加偏好，或在日常对话中自动积累、更新与纠偏。",
                            style = MikaType.Caption,
                            color = c.ink3,
                        )
                    } else {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .clip(MikaShapes.Card)
                                .background(c.fill)
                                .padding(12.dp),
                        ) {
                            Text(
                                renderedText,
                                Modifier.testTag("portrait-full-preview"),
                                style = MikaType.Caption,
                                color = c.ink2,
                            )
                        }
                    }
                    RowActions {
                        MikaButton("手动添加", { addingNew = true }, size = ButtonSize.Small)
                        MikaButton(
                            "回滚上一版 (${portraitState.snapshots.size})",
                            {
                                scope.launch(Dispatchers.IO) {
                                    val res = runtime.activeMemoryProvider().rollback()
                                    feedbackBanner = when (res) {
                                        is PortraitMutationResult.Applied -> "已回滚到上一版本快照"
                                        is PortraitMutationResult.Rejected -> res.detail
                                    }
                                }
                            },
                            kind = ButtonKind.Tonal,
                            size = ButtonSize.Small,
                            enabled = portraitState.snapshots.isNotEmpty(),
                        )
                    }
                }
            }

            PortraitCategory.entries.forEach { cat ->
                val catEntries = portraitState.coreEntries.filter { it.category == cat }
                if (catEntries.isNotEmpty()) {
                    GroupLabel("${cat.displayName} (${catEntries.size})")
                    GroupCard {
                        catEntries.forEachIndexed { idx, entry ->
                            val badge = buildString {
                                if (entry.pinned) append("已置顶（后台不可覆盖）")
                                else if (entry.explicitInstruction) append("显式指令 · 确认 ${entry.confirmCount} 次")
                                else append("稳定习惯 · 确认 ${entry.confirmCount} 次")
                            }
                            ListRow(
                                icon = if (entry.pinned) MikaIcons.Lock else MikaIcons.Check,
                                title = entry.content,
                                subtitle = badge,
                                first = idx == 0,
                                onClick = { selectedEntryAction = entry },
                            )
                        }
                    }
                }
            }

            GroupLabel("临时候选区（偶发行为缓冲 · 再次确认自动晋升）")
            GroupCard {
                if (portraitState.candidates.isEmpty()) {
                    EmptyNote("暂无待观察的偶发候选记录")
                } else {
                    portraitState.candidates.forEachIndexed { idx, cand ->
                        Column {
                            ListRow(
                                icon = MikaIcons.Spark,
                                title = cand.content,
                                subtitle = "${cand.category.displayName} · 出现 ${cand.confirmCount} 次",
                                first = idx == 0,
                            )
                            RowActions {
                                MikaButton(
                                    "晋升为核心",
                                    {
                                        scope.launch(Dispatchers.IO) {
                                            val res = runtime.activeMemoryProvider().promoteCandidate(cand.id, pinned = false)
                                            feedbackBanner = if (res is PortraitMutationResult.Rejected) res.detail else "已晋升为核心（后续可随对话动态调整）"
                                        }
                                    },
                                    size = ButtonSize.Small,
                                )
                                MikaButton(
                                    "忽略删除",
                                    {
                                        scope.launch(Dispatchers.IO) {
                                            runtime.activeMemoryProvider().deleteEntry(cand.id)
                                        }
                                    },
                                    kind = ButtonKind.Tonal,
                                    size = ButtonSize.Small,
                                )
                            }
                        }
                    }
                }
            }
        }

        GroupLabel("记忆扩展提供方（MemoryProvider）")
        GroupCard {
            val kinds = MemoryProviderKind.entries
            val selectedKind = MemoryProviderKind.fromWire(switches.memoryProviderKind)
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SegmentedControl(
                    options = kinds.map { it.displayName },
                    selected = kinds.indexOf(selectedKind),
                    onSelect = { idx ->
                        settings.update { it.copy(memoryProviderKind = kinds[idx].wire) }
                    },
                )
                if (selectedKind == MemoryProviderKind.Mem0Rest) {
                    var endpoint by remember(switches.mem0Endpoint) { mutableStateOf(switches.mem0Endpoint) }
                    var userId by remember(switches.mem0UserId) { mutableStateOf(switches.mem0UserId) }
                    var keyInput by remember(mem0KeyDraft) { mutableStateOf(mem0KeyDraft) }
                    MikaTextField(
                        value = endpoint,
                        onValueChange = { endpoint = it },
                        label = { Text("Mem0 Endpoint (如 https://api.mem0.ai)") },
                        modifier = Modifier.fillMaxWidth().keepsKeyboard(),
                    )
                    MikaTextField(
                        value = userId,
                        onValueChange = { userId = it },
                        label = { Text("User ID") },
                        modifier = Modifier.fillMaxWidth().keepsKeyboard(),
                    )
                    MikaTextField(
                        value = keyInput,
                        onValueChange = { keyInput = it },
                        label = { Text("API Key（Keystore AES-GCM 加密保存）") },
                        modifier = Modifier.fillMaxWidth().keepsKeyboard(),
                    )
                    MikaButton(
                        "保存 Mem0 配置",
                        onClick = {
                            settings.update { it.copy(mem0Endpoint = endpoint.trim(), mem0UserId = userId.trim().ifEmpty { "default" }) }
                            scope.launch(Dispatchers.IO) {
                                runtime.saveMem0ApiKey(keyInput)
                                mem0KeyDraft = keyInput.trim()
                                feedbackBanner = "已加密保存 Mem0 扩展配置（本地缓存仍同步生效）"
                            }
                        },
                        size = ButtonSize.Small,
                    )
                } else {
                    Text(
                        "当前启用本地端侧加密肖像引擎（Android Keystore + 双重脱敏硬拦截），预留 Mem0 /v1/memories 扩展适配随时可切。",
                        style = MikaType.Caption,
                        color = c.ink3,
                    )
                }
            }
        }

        GroupLabel("自动蒸馏沉淀技能（${distilledSkills.size} 条）")
        GroupCard {
            if (distilledSkills.isEmpty()) {
                EmptyNote("多步任务成功后会自动去噪蒸馏为可复用技能并记录在此")
            } else {
                distilledSkills.forEachIndexed { idx, route ->
                    val pkgLabel = route.packages.firstOrNull()?.substringAfterLast('.') ?: "通用"
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                route.template,
                                style = MikaType.BodyStrong,
                                color = c.ink,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "$pkgLabel · ${route.steps.size} 步 · 成功 ${route.successes} 次",
                                style = MikaType.Caption,
                                color = c.ink3,
                            )
                        }
                        MikaSwitch(
                            checked = !route.disabled,
                            onCheckedChange = { enabled ->
                                scope.launch(Dispatchers.IO) {
                                    SqliteSkillStore.shared(context).setDisabled(route.id, !enabled)
                                    skillsTick++
                                }
                            },
                        )
                        Text(
                            "删除",
                            Modifier
                                .clip(MikaShapes.Pill)
                                .clickable {
                                    scope.launch(Dispatchers.IO) {
                                        SqliteSkillStore.shared(context).remove(route.id)
                                        skillsTick++
                                    }
                                }
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                            style = MikaType.Caption,
                            color = c.bad,
                        )
                    }
                    if (idx < distilledSkills.lastIndex) {
                        Spacer(Modifier.height(2.dp))
                    }
                }
            }
        }

        GroupCard {
            ListRow(
                MikaIcons.Close,
                "一键清空用户肖像",
                first = true,
                titleColor = c.bad,
                tone = TileTone.Bad,
                onClick = { confirmClear = true },
            )
        }
        FooterNote("所有用户肖像条目经 Android Keystore AES-GCM 加密保存；任何密码、验证码、银行卡、身份证、手机号与 API Key 将被硬拦截。")
        } else {
            MistakeLedgerTabContent(
                mistakeStore = mistakeStore,
                mistakeState = mistakeState,
                lastMistakeReview = lastMistakeReview,
                onAdd = { addingMistake = true },
                onAction = { selectedMistakeAction = it },
                onClearAll = { confirmClearMistakes = true },
            )
        }
    }

    selectedMistakeAction?.let { entry ->
        ActionSheet(
            "[${entry.scene}] ${entry.mistakeOrMiss}",
            listOf(
                SheetAction("编辑（自动置顶保护）") { editingMistake = entry },
                SheetAction("删除此条", destructive = true) {
                    scope.launch(Dispatchers.IO) {
                        mistakeStore?.delete(entry.id)
                        feedbackBanner = "已删除错题条目"
                    }
                },
            ),
            onDismiss = { selectedMistakeAction = null },
        )
    }

    if (addingMistake) {
        MistakeEditDialog(
            title = "手动添加避坑经验",
            initialScene = "",
            initialMistake = "",
            initialRule = "",
            onDismiss = { addingMistake = false },
            onSave = { scene, mistake, rule ->
                scope.launch(Dispatchers.IO) {
                    val res = mistakeStore?.record(scene, mistake, rule, pinned = true)
                    when (res) {
                        is MistakeMutationResult.Applied -> {
                            addingMistake = false
                            feedbackBanner = "已加密保存到 AI 错题本"
                        }
                        is MistakeMutationResult.Rejected -> feedbackBanner = res.detail
                        null -> {}
                    }
                }
            },
        )
    }

    editingMistake?.let { target ->
        MistakeEditDialog(
            title = "编辑错题（将自动置顶）",
            initialScene = target.scene,
            initialMistake = target.mistakeOrMiss,
            initialRule = target.avoidanceRule,
            onDismiss = { editingMistake = null },
            onSave = { scene, mistake, rule ->
                scope.launch(Dispatchers.IO) {
                    val res = mistakeStore?.updateManual(target.id, scene, mistake, rule)
                    when (res) {
                        is MistakeMutationResult.Applied -> {
                            editingMistake = null
                            feedbackBanner = "已更新并置顶错题"
                        }
                        is MistakeMutationResult.Rejected -> feedbackBanner = res.detail
                        null -> {}
                    }
                }
            },
        )
    }

    if (confirmClearMistakes) {
        MikaDialog(
            onDismissRequest = { confirmClearMistakes = false },
            title = { Text("清空全部 AI 错题本？") },
            text = { Text("将清除全部已记录的跨任务错题与避坑经验，此操作不可恢复。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClearMistakes = false
                        scope.launch(Dispatchers.IO) {
                            mistakeStore?.clearAll()
                            feedbackBanner = "已清空 AI 错题本"
                        }
                    },
                ) { Text("确认清空", color = c.bad) }
            },
            dismissButton = { TextButton({ confirmClearMistakes = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    selectedEntryAction?.let { entry ->
        ActionSheet(
            entry.content,
            listOf(
                SheetAction(if (entry.pinned) "解锁（允许随对话动态调整）" else "锁定置顶（禁止 AI 自动改写）") {
                    scope.launch(Dispatchers.IO) {
                        val res = runtime.activeMemoryProvider().setPinned(entry.id, !entry.pinned)
                        feedbackBanner = when (res) {
                            is PortraitMutationResult.Applied -> if (entry.pinned) "已解锁，后续可随对话演化更新" else "已锁定置顶保护"
                            is PortraitMutationResult.Rejected -> res.detail
                        }
                    }
                },
                SheetAction("编辑") { editingEntry = entry },
                SheetAction("删除此条", destructive = true) {
                    scope.launch(Dispatchers.IO) {
                        runtime.activeMemoryProvider().deleteEntry(entry.id)
                    }
                },
            ),
            onDismiss = { selectedEntryAction = null },
        )
    }

    if (addingNew) {
        PortraitEditDialog(
            title = "手动添加用户肖像",
            initialCategory = PortraitCategory.BasicPreference,
            initialText = "",
            onDismiss = { addingNew = false },
            onSave = { cat, text ->
                scope.launch(Dispatchers.IO) {
                    val res = runtime.activeMemoryProvider().addManual(cat, text, pinned = false)
                    when (res) {
                        is PortraitMutationResult.Applied -> addingNew = false
                        is PortraitMutationResult.Rejected -> feedbackBanner = res.detail
                    }
                }
            },
        )
    }

    editingEntry?.let { target ->
        PortraitEditDialog(
            title = "编辑用户肖像",
            initialCategory = target.category,
            initialText = target.content,
            onDismiss = { editingEntry = null },
            onSave = { cat, text ->
                scope.launch(Dispatchers.IO) {
                    val res = runtime.activeMemoryProvider().editManual(target.id, cat, text, pinned = target.pinned)
                    when (res) {
                        is PortraitMutationResult.Applied -> editingEntry = null
                        is PortraitMutationResult.Rejected -> feedbackBanner = res.detail
                    }
                }
            },
        )
    }

    if (confirmClear) {
        MikaDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空全部用户肖像？") },
            text = { Text("将清除全部核心肖像、候选缓冲与历史快照，此操作不可恢复。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClear = false
                        scope.launch(Dispatchers.IO) {
                            runtime.activeMemoryProvider().clearAll()
                            feedbackBanner = "已清空用户肖像记忆"
                        }
                    },
                ) { Text("确认清空", color = c.bad) }
            },
            dismissButton = { TextButton({ confirmClear = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun PortraitEditDialog(
    title: String,
    initialCategory: PortraitCategory,
    initialText: String,
    onDismiss: () -> Unit,
    onSave: (PortraitCategory, String) -> Unit,
) {
    var category by remember(initialCategory) { mutableStateOf(initialCategory) }
    var text by remember(initialText) { mutableStateOf(initialText) }
    val cats = PortraitCategory.entries
    MikaDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            KeyboardDismissArea {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SegmentedControl(
                        options = cats.map {
                            when (it) {
                                PortraitCategory.BasicPreference -> "偏好"
                                PortraitCategory.AppsAndHabits -> "App"
                                PortraitCategory.InteractionStyle -> "风格"
                                PortraitCategory.OperationTaboos -> "禁忌"
                            }
                        },
                        selected = cats.indexOf(category),
                        onSelect = { idx -> category = cats[idx] },
                    )
                    MikaTextField(
                        value = text,
                        onValueChange = { text = it.take(UserPortraitStore.MAX_SINGLE_ENTRY_CHARS) },
                        label = { Text("内容（最多 ${UserPortraitStore.MAX_SINGLE_ENTRY_CHARS} 字，自动置顶保护）") },
                        modifier = Modifier.fillMaxWidth().keepsKeyboard(),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(category, text) }, enabled = text.isNotBlank()) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}


@Composable
private fun MistakeLedgerTabContent(
    mistakeStore: MistakeLedgerStore?,
    mistakeState: com.wangzan101.mika.core.learn.memory.MistakeLedgerState?,
    lastMistakeReview: com.wangzan101.mika.memory.DistillStatusRecord?,
    onAdd: () -> Unit,
    onAction: (MistakeEntry) -> Unit,
    onClearAll: () -> Unit,
) {
    val c = MikaTheme.colors
    if (mistakeStore == null || mistakeState == null) {
        GroupCard { EmptyNote("正在解密加载 AI 错题本…") }
        return
    }
    val entries = mistakeState.entries
    val usedChars = remember(mistakeState) { mistakeStore.totalCharCount(entries) }
    val maxChars = mistakeStore.maxTotalChars
    val maxEntries = mistakeStore.maxEntries
    val ratio = (usedChars.toFloat() / maxChars.toFloat()).coerceIn(0f, 1f)
    val gaugeColor = when {
        usedChars >= maxChars - 20 || entries.size >= maxEntries -> c.bad
        usedChars >= maxChars - 80 -> c.warn
        else -> c.ok
    }

    GroupLabel("错题本容量概览（最多 $maxEntries 条 · $maxChars 字）")
    GroupCard {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "已记录 ${entries.size} / $maxEntries 条",
                    Modifier.weight(1f),
                    style = MikaType.BodyStrong,
                    color = c.ink,
                )
                Text(
                    "$usedChars / $maxChars 字",
                    Modifier.testTag("mistake-char-counter"),
                    style = MikaType.BodyStrong,
                    color = gaugeColor,
                )
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(c.neutralSoft),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(ratio.coerceAtLeast(if (usedChars > 0) 0.03f else 0f))
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(gaugeColor),
                )
            }
            Text(
                "仅作为历史软参考注入最相关的 2–3 条；若界面改版或 AI 自由探索跑通原路，旧错题会自动降权淘汰。",
                style = MikaType.Caption,
                color = c.ink3,
            )
            val reviewText = remember(lastMistakeReview) {
                val rec = lastMistakeReview
                when {
                    rec == null -> "最近错题复盘：尚未触发"
                    !rec.ok -> "最近复盘异常（${formatDistillTime(rec.atMs)}）：${rec.detail}"
                    else -> "最近复盘：${formatDistillTime(rec.atMs)} · ${rec.detail}"
                }
            }
            Text(
                reviewText,
                Modifier.testTag("mistake-review-status"),
                style = MikaType.Caption,
                color = if (lastMistakeReview?.ok == false) c.bad else c.ink3,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            RowActions {
                MikaButton("手动添加", onAdd, size = ButtonSize.Small)
            }
        }
    }

    GroupLabel("已记录的错误 / 漏项教训（点击编辑或删除）")
    GroupCard {
        if (entries.isEmpty()) {
            EmptyNote("暂无错题记录。任务中出现失败、反复重试、漏项或纠偏时会自动异步提炼避坑经验。")
        } else {
            entries.forEachIndexed { idx, entry ->
                val badge = buildString {
                    if (entry.pinned) append("已置顶")
                    else append("命中 ${entry.hitCount} 次")
                    append(" · 参考规则：${entry.avoidanceRule}")
                }
                ListRow(
                    icon = if (entry.pinned) MikaIcons.Lock else MikaIcons.Spark,
                    title = "[${entry.scene}] ${entry.mistakeOrMiss}",
                    subtitle = badge,
                    first = idx == 0,
                    onClick = { onAction(entry) },
                )
            }
        }
    }

    GroupCard {
        ListRow(
            MikaIcons.Close,
            "一键清空 AI 错题本",
            first = true,
            titleColor = c.bad,
            tone = TileTone.Bad,
            onClick = onClearAll,
        )
    }
    FooterNote("所有错题本条目同样经过 Keystore AES-GCM 加密与敏感信息硬拦截（严禁写入密码、验证码、卡号、手机号、API Key）。")
}

@Composable
private fun MistakeEditDialog(
    title: String,
    initialScene: String,
    initialMistake: String,
    initialRule: String,
    onDismiss: () -> Unit,
    onSave: (scene: String, mistake: String, rule: String) -> Unit,
) {
    var scene by remember(initialScene) { mutableStateOf(initialScene) }
    var mistake by remember(initialMistake) { mutableStateOf(initialMistake) }
    var rule by remember(initialRule) { mutableStateOf(initialRule) }
    MikaDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            KeyboardDismissArea {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    MikaTextField(
                        value = scene,
                        onValueChange = { scene = it.take(MistakeLedgerStore.MAX_SCENE_CHARS) },
                        label = { Text("适用场景（如：王者荣耀 / 邮箱领奖）") },
                        modifier = Modifier.fillMaxWidth().keepsKeyboard(),
                    )
                    MikaTextField(
                        value = mistake,
                        onValueChange = { mistake = it.take(MistakeLedgerStore.MAX_MISTAKE_CHARS) },
                        label = { Text("曾遇错误或漏项") },
                        modifier = Modifier.fillMaxWidth().keepsKeyboard(),
                    )
                    MikaTextField(
                        value = rule,
                        onValueChange = { rule = it.take(MistakeLedgerStore.MAX_RULE_CHARS) },
                        label = { Text("避坑参考建议（保存后自动置顶）") },
                        modifier = Modifier.fillMaxWidth().keepsKeyboard(),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(scene, mistake, rule) }, enabled = scene.isNotBlank() && rule.isNotBlank()) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}


@Composable
private fun BehaviorDocTabContent(
    content: String,
    onSave: (String) -> Unit,
    onReset: () -> Unit,
) {
    val c = MikaTheme.colors
    var draft by remember(content) { mutableStateOf(content) }

    GroupLabel("AI 行为标准文档（docs/BEHAVIOR.md · ${draft.length} / ${BehaviorDocPolicy.MAX_CHARS} 字）")
    GroupCard {
        Column(
            Modifier
                .fillMaxWidth()
                .keepsKeyboard()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "明确具体指令走最短路径直达；开放性/扫尾目标自由探索并自检漏项。内核级工具协议与付款/删除/外发确认红线由底层只读锁定。",
                style = MikaType.Caption,
                color = c.ink3,
            )
            MikaTextField(
                value = draft,
                onValueChange = { draft = it.take(BehaviorDocPolicy.MAX_CHARS) },
                label = { Text("BEHAVIOR.md 正文") },
                singleLine = false,
                minLines = 8,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("behavior-doc-editor"),
            )
            RowActions {
                MikaButton("保存 BEHAVIOR.md", { onSave(draft) }, size = ButtonSize.Small)
                MikaButton("恢复默认", onReset, kind = ButtonKind.Tonal, size = ButtonSize.Small)
            }
        }
    }
    FooterNote("保存前自动经过 SensitiveFilter 敏感词拦截；三份内置文档（BEHAVIOR.md / USER_PORTRAIT.md / MISTAKES.md）各自独立维护、按固定前缀注入。")
}
