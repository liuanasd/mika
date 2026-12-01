package com.wangzan101.mika.settings.ui.models

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.R
import com.wangzan101.mika.settings.ApiModelScanner
import com.wangzan101.mika.settings.DiscoveredModelItem
import com.wangzan101.mika.settings.ModelImportSummary
import com.wangzan101.mika.settings.ModelOptions
import com.wangzan101.mika.settings.ProviderConfig
import com.wangzan101.mika.settings.ProviderScanPhase
import com.wangzan101.mika.settings.ProviderStore
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.FooterNote
import com.wangzan101.mika.ui.components.Hairline
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.MikaTextField
import com.wangzan101.mika.ui.components.PageBackground
import com.wangzan101.mika.ui.components.PillTone
import com.wangzan101.mika.ui.components.StatusPill
import com.wangzan101.mika.ui.components.TopBar
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaRadius
import com.wangzan101.mika.ui.theme.MikaShapes
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.launch

private enum class ScanFilter(val label: String) {
    All("全部"),
    NewOnly("仅新增"),
    ChatOnly("对话模型"),
    VisionOnly("支持视觉"),
}

/**
 * 「一键扫描导入 API 全部模型」页面：
 * - 自动并发扫描已配置的全部（或单个）API 所拥有的全部模型；
 * - 也支持展开「扫描新 API」，直接粘贴 Base URL + API Key 一键扫描并新建服务商导入全部模型；
 * - 导入后支持一键跳转到「测试全部模型」验证连通性与工具调用。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ModelBatchImportScreen(
    store: ProviderStore,
    providerIdFilter: String? = null,
    title: String = "一键扫描导入全部模型",
    onImported: (ModelImportSummary) -> Unit = {},
    onOpenBatchTest: ((String?) -> Unit)? = null,
    onBack: () -> Unit,
) {
    val c = MikaTheme.colors
    val scope = rememberCoroutineScope()
    val scanner = remember(store, providerIdFilter) { ApiModelScanner() }
    val state by scanner.state.collectAsState()
    val providersNow by store.providers.collectAsState()

    var filter by rememberSaveable { mutableStateOf(ScanFilter.All) }
    var query by rememberSaveable { mutableStateOf("") }
    var importing by remember { mutableStateOf(false) }
    var customOpen by rememberSaveable { mutableStateOf(providersNow.isEmpty() && providerIdFilter == null) }
    var customName by rememberSaveable { mutableStateOf("") }
    var customBaseUrl by rememberSaveable { mutableStateOf("") }
    var customApiKey by rememberSaveable { mutableStateOf("") }
    var customKind by rememberSaveable { mutableStateOf(ProviderConfig.Kind.OpenAiCompat) }

    fun startConfiguredScan() {
        scanner.scanConfiguredProviders(scope, store, providerIdFilter)
    }

    LaunchedEffect(providerIdFilter) {
        if (providersNow.any { providerIdFilter == null || it.id == providerIdFilter }) {
            startConfiguredScan()
        }
    }
    DisposableEffect(scanner) {
        onDispose { scanner.cancel() }
    }

    val shown = remember(state.items, filter, query) {
        val q = query.trim().lowercase()
        state.items.filter { item ->
            val passFilter = when (filter) {
                ScanFilter.All -> true
                ScanFilter.NewOnly -> item.isNew
                ScanFilter.ChatOnly -> item.likelyChat
                ScanFilter.VisionOnly -> item.model.vision == true
            }
            val passQuery = q.isEmpty() ||
                item.model.id.lowercase().contains(q) ||
                item.model.displayName.lowercase().contains(q) ||
                item.providerName.lowercase().contains(q)
            passFilter && passQuery
        }
    }

    PageBackground {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.navigationBars).windowInsetsPadding(WindowInsets.ime)) {
            TopBar(title, MikaIcons.Back, onBack, stringResource(R.string.back))

            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                val summaryText = when {
                    state.scanning -> "正在扫描 API 模型目录 (${state.doneProviders}/${state.providers.size}) · 已发现 ${state.totalDiscovered} 个模型"
                    state.totalDiscovered > 0 -> "已发现 ${state.totalDiscovered} 个模型 · 新增 ${state.totalNew} 个 · 已选 ${state.selectedCount} 个"
                    else -> "扫描 API 的 /models 接口，一键拉取并导入账号拥有的全部模型。"
                }
                Text(summaryText, style = MikaType.Caption, color = c.ink2)

                state.error?.let { err ->
                    Text(err, Modifier.padding(top = 6.dp), style = MikaType.Caption, color = c.bad)
                }

                state.lastImport?.let { imp ->
                    Column(
                        Modifier
                            .padding(top = 8.dp)
                            .fillMaxWidth()
                            .clip(MikaShapes.Chip)
                            .background(c.okSoft)
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                            .testTag("batch-import-success"),
                    ) {
                        Text(
                            "导入完成：已为 ${imp.providerCount} 个 API 导入 ${imp.importedCount} 个模型（新增 ${imp.newlyAddedCount} 个）",
                            style = MikaType.BodyStrong,
                            color = c.ok,
                        )
                        if (onOpenBatchTest != null && imp.importedCount > 0) {
                            Spacer(Modifier.height(6.dp))
                            MikaButton(
                                "立即测试已导入模型",
                                { onOpenBatchTest(providerIdFilter ?: imp.firstProviderId) },
                                Modifier.fillMaxWidth().testTag("batch-import-go-test"),
                                kind = ButtonKind.Secondary,
                                size = ButtonSize.Medium,
                            )
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.scanning) {
                        MikaButton(
                            "停止扫描",
                            { scanner.cancel() },
                            Modifier.weight(1f).testTag("batch-import-stop"),
                            kind = ButtonKind.Secondary,
                        )
                    } else {
                        MikaButton(
                            if (providerIdFilter != null) "重新扫描此 API" else "一键扫描全部 API",
                            { startConfiguredScan() },
                            Modifier.weight(1f).testTag("batch-import-scan"),
                            kind = if (state.selectedCount > 0) ButtonKind.Secondary else ButtonKind.Primary,
                            enabled = providersNow.any { providerIdFilter == null || it.id == providerIdFilter },
                        )
                    }
                    MikaButton(
                        if (importing) "正在导入…" else "一键导入 (${state.selectedCount})",
                        {
                            if (importing || state.selectedCount == 0) return@MikaButton
                            importing = true
                            scope.launch {
                                try {
                                    val result = scanner.importSelected(store)
                                    onImported(result)
                                } finally {
                                    importing = false
                                }
                            }
                        },
                        Modifier.weight(1f).testTag("batch-import-commit"),
                        enabled = !state.scanning && !importing && state.selectedCount > 0,
                    )
                }

                if (providerIdFilter == null) {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(MikaRadius.Tile))
                            .background(c.surface)
                            .clickable { customOpen = !customOpen }
                            .padding(horizontal = 12.dp, vertical = 9.dp)
                            .testTag("batch-import-toggle-custom"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(MikaIcons.Key, null, Modifier.size(16.dp), tint = c.accent)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (customOpen) "收起：扫描新 API 地址" else "扫描新 API 地址（粘贴 Base URL + Key 一键导入）",
                            style = MikaType.Caption,
                            color = c.accent,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (customOpen) {
                        Column(
                            Modifier
                                .padding(top = 8.dp)
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(MikaRadius.Tile))
                                .background(c.surface)
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(
                                    ProviderConfig.Kind.OpenAiCompat to "OpenAI 兼容",
                                    ProviderConfig.Kind.Anthropic to "Anthropic",
                                    ProviderConfig.Kind.Gemini to "Gemini",
                                ).forEach { (kind, label) ->
                                    val picked = customKind == kind
                                    Box(
                                        Modifier
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(if (picked) c.accentSoft else c.bg)
                                            .clickable { customKind = kind }
                                            .padding(horizontal = 10.dp, vertical = 5.dp),
                                    ) {
                                        Text(label, style = MikaType.Caption, color = if (picked) c.accent else c.ink2)
                                    }
                                }
                            }
                            MikaTextField(
                                value = customBaseUrl,
                                onValueChange = { customBaseUrl = it },
                                modifier = Modifier.fillMaxWidth().testTag("batch-import-custom-url"),
                                label = { Text("API 地址（Base URL）") },
                                placeholder = { Text("https://api.example.com/v1") },
                                singleLine = true,
                            )
                            MikaTextField(
                                value = customApiKey,
                                onValueChange = { customApiKey = it },
                                modifier = Modifier.fillMaxWidth().testTag("batch-import-custom-key"),
                                label = { Text("API Key") },
                                placeholder = { Text("sk-...") },
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true,
                            )
                            MikaTextField(
                                value = customName,
                                onValueChange = { customName = it },
                                modifier = Modifier.fillMaxWidth().testTag("batch-import-custom-name"),
                                label = { Text("服务商名称（选填，留空自动识别）") },
                                singleLine = true,
                            )
                            MikaButton(
                                if (state.scanning) "正在扫描此 API…" else "扫描此 API 全部模型",
                                {
                                    scanner.scanCustomApi(scope, store, customName, customKind, customBaseUrl, customApiKey)
                                },
                                Modifier.fillMaxWidth().testTag("batch-import-scan-custom"),
                                enabled = !state.scanning && customBaseUrl.isNotBlank(),
                                size = ButtonSize.Medium,
                            )
                        }
                    }
                }

                if (state.providers.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        state.providers.forEach { ps ->
                            val (label, tone) = when (ps.phase) {
                                ProviderScanPhase.Pending -> "${ps.providerName}: 等待" to PillTone.Neutral
                                ProviderScanPhase.Scanning -> "${ps.providerName}: 扫描中…" to PillTone.Accent
                                ProviderScanPhase.Done -> "${ps.providerName}: ${ps.discoveredCount}个(+${ps.newCount}新)" to PillTone.Ok
                                ProviderScanPhase.Failed -> "${ps.providerName}: 失败" to PillTone.Warn
                            }
                            StatusPill(label, tone)
                        }
                    }
                    state.providers.filter { it.phase == ProviderScanPhase.Failed && !it.error.isNullOrBlank() }.forEach { ps ->
                        Text(
                            "${ps.providerName}：${ps.error}",
                            Modifier.padding(top = 4.dp),
                            style = MikaType.Hint,
                            color = c.bad,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                if (state.totalDiscovered > 0) {
                    Spacer(Modifier.height(8.dp))
                    MikaTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.fillMaxWidth().testTag("batch-import-search"),
                        placeholder = { Text("搜索模型 ID（如 claude / gpt / gemini / deepseek）") },
                        singleLine = true,
                    )
                    Spacer(Modifier.height(8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        ScanFilter.entries.forEach { f ->
                            val picked = filter == f
                            val count = when (f) {
                                ScanFilter.All -> state.totalDiscovered
                                ScanFilter.NewOnly -> state.totalNew
                                ScanFilter.ChatOnly -> state.items.count { it.likelyChat }
                                ScanFilter.VisionOnly -> state.items.count { it.model.vision == true }
                            }
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(if (picked) c.accentSoft else c.surface)
                                    .clickable { filter = f }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                            ) {
                                Text(
                                    "${f.label} ($count)",
                                    style = MikaType.Caption,
                                    color = if (picked) c.accent else c.ink2,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        val visibleKeys = shown.map { it.key }.toSet()
                        Text(
                            "全选当前(${shown.size})",
                            style = MikaType.Caption,
                            color = c.accent,
                            modifier = Modifier.clickable { scanner.setSelectionForKeys(visibleKeys, true) },
                        )
                        Text(
                            "仅选对话模型",
                            style = MikaType.Caption,
                            color = c.accent,
                            modifier = Modifier.clickable { scanner.selectOnlyChat(visibleKeys) },
                        )
                        Text(
                            "取消当前勾选",
                            style = MikaType.Caption,
                            color = c.ink2,
                            modifier = Modifier.clickable { scanner.setSelectionForKeys(visibleKeys, false) },
                        )
                    }
                }
            }

            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            ) {
                itemsIndexed(shown, key = { _, it -> it.key }) { idx, item ->
                    if (idx > 0) Hairline()
                    DiscoveredModelRow(item) { scanner.toggleSelection(item.key) }
                }
                item {
                    Spacer(Modifier.height(12.dp))
                    FooterNote("说明：扫描自动调用各 API 的 /models（含 /v1/models 自动回退）拉取账号下全部模型；导入时自动保留原有手填与已验证记录，不会覆盖你的密钥。")
                }
            }
        }
    }
}

@Composable
private fun DiscoveredModelRow(
    item: DiscoveredModelItem,
    onToggle: () -> Unit,
) {
    val c = MikaTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            checked = item.selected,
            onCheckedChange = { onToggle() },
        )
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(
                item.model.id,
                style = MikaType.BodyStrong,
                fontFamily = FontFamily.Monospace,
                color = c.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val tags = buildList {
                add(item.providerName)
                if (item.model.vision == true) add("视觉")
                if (item.model.toolCalls == true) add("工具")
                if (item.model.reasoning == true) add("推理")
                item.model.contextTokens?.let { add(ModelOptions.contextLabel(it)) }
                if (!item.likelyChat) add("非对话")
            }.joinToString(" · ")
            Text(
                tags,
                style = MikaType.Caption,
                color = c.ink2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        StatusPill(
            if (item.isNew) "新增" else "已有",
            if (item.isNew) PillTone.Ok else PillTone.Neutral,
        )
    }
}
