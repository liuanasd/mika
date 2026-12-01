package com.wangzan101.mika.settings.ui.models

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.R
import com.wangzan101.mika.settings.BatchProbeStatus
import com.wangzan101.mika.settings.ModelBatchProber
import com.wangzan101.mika.settings.ModelProbeItem
import com.wangzan101.mika.settings.ProviderStore
import com.wangzan101.mika.settings.markVerified
import com.wangzan101.mika.ui.components.FooterNote
import com.wangzan101.mika.ui.components.Hairline
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.PageBackground
import com.wangzan101.mika.ui.components.PillTone
import com.wangzan101.mika.ui.components.StatusPill
import com.wangzan101.mika.ui.components.TopBar
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaRadius
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType

private enum class ProbeFilter(val label: String) {
    All("全部"),
    Available("可用"),
    Failed("不可用"),
}

/**
 * 「测试全部模型」检测页：并发探测全部(或单服务商)模型的连通性、工具调用支持与延迟。
 */
@Composable
fun ModelBatchProbeScreen(
    store: ProviderStore,
    providerIdFilter: String? = null,
    title: String = "测试全部模型",
    onSetMain: ((providerId: String, modelId: String) -> Unit)? = null,
    onBack: () -> Unit,
) {
    val c = MikaTheme.colors
    val scope = rememberCoroutineScope()
    val prober = remember(store, providerIdFilter) { ModelBatchProber() }
    val state by prober.state.collectAsState()
    var filter by rememberSaveable { mutableStateOf(ProbeFilter.All) }
    val roles by store.roles.collectAsState()
    val configs by store.configs.collectAsState()
    val currentMainCfg = remember(roles, configs) {
        roles.resolveConfig(com.wangzan101.mika.core.model.ModelRole.Main)?.let { id ->
            configs.firstOrNull { it.id == id }
        }
    }

    val candidates = remember(store.providers.collectAsState().value, store.configs.collectAsState().value, providerIdFilter) {
        ModelBatchProber.collectCandidates(store, providerIdFilter)
    }

    fun launchAll(onlyFailed: Boolean = false) {
        prober.start(
            scope = scope,
            candidates = candidates,
            onlyFailed = onlyFailed,
            probe = { pid, mid -> ModelBatchProber.probeWithStore(store, pid, mid) },
            onVerified = { pid, mid -> store.markVerified(pid, mid) },
        )
    }

    LaunchedEffect(candidates.size) {
        if (state.items.isEmpty() && candidates.isNotEmpty()) {
            launchAll(onlyFailed = false)
        }
    }
    DisposableEffect(prober) {
        onDispose { prober.cancel() }
    }

    val shown = remember(state.items, filter) {
        when (filter) {
            ProbeFilter.All -> state.items
            ProbeFilter.Available -> state.items.filter { it.status == BatchProbeStatus.Ok || it.status == BatchProbeStatus.NoTools }
            ProbeFilter.Failed -> state.items.filter { it.status == BatchProbeStatus.Failed }
        }
    }

    PageBackground {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.navigationBars).windowInsetsPadding(WindowInsets.ime)) {
            TopBar(title, MikaIcons.Back, onBack, stringResource(R.string.back))

            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                val summary = if (state.total == 0) {
                    "当前暂无已配置的模型，请先连接服务商并拉取模型列表。"
                } else {
                    "进度 ${state.doneCount}/${state.total} · 可用 ${state.okCount} · 仅对话 ${state.noToolsCount} · 失败 ${state.failedCount}"
                }
                Text(summary, style = MikaType.Caption, color = c.ink2)
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.running) {
                        MikaButton("停止检测", { prober.cancel() }, Modifier.weight(1f).testTag("batch-probe-stop"))
                    } else {
                        MikaButton(
                            if (state.items.isEmpty()) "开始测试全部" else "重新测试全部",
                            { launchAll(onlyFailed = false) },
                            Modifier.weight(1f).testTag("batch-probe-start"),
                            enabled = candidates.isNotEmpty(),
                        )
                        if (state.failedCount > 0) {
                            MikaButton(
                                "重测失败(${state.failedCount})",
                                { launchAll(onlyFailed = true) },
                                Modifier.weight(1f).testTag("batch-probe-retry-failed"),
                            )
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ProbeFilter.entries.forEach { f ->
                        val selected = filter == f
                        val count = when (f) {
                            ProbeFilter.All -> state.total
                            ProbeFilter.Available -> state.okCount + state.noToolsCount
                            ProbeFilter.Failed -> state.failedCount
                        }
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(16.dp))
                                .background(if (selected) c.accentSoft else c.surface)
                                .clickable { filter = f }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(
                                "${f.label} ($count)",
                                style = MikaType.Caption,
                                color = if (selected) c.accent else c.ink2,
                            )
                        }
                    }
                }
            }

            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 24.dp),
            ) {
                itemsIndexed(shown, key = { _, item -> item.key }) { i, item ->
                    val shape = RoundedCornerShape(
                        topStart = if (i == 0) MikaRadius.Card else 0.dp,
                        topEnd = if (i == 0) MikaRadius.Card else 0.dp,
                        bottomStart = if (i == shown.lastIndex) MikaRadius.Card else 0.dp,
                        bottomEnd = if (i == shown.lastIndex) MikaRadius.Card else 0.dp,
                    )
                    Box(Modifier.fillMaxWidth().clip(shape).background(c.surface)) {
                        val isMain = currentMainCfg?.providerId == item.providerId && currentMainCfg.model == item.modelId
                        ProbeResultRow(
                            item = item,
                            first = i == 0,
                            isMain = isMain,
                            onSetMain = if (onSetMain != null && !isMain && item.status == BatchProbeStatus.Ok) {
                                { onSetMain(item.providerId, item.modelId) }
                            } else null,
                        )
                    }
                }
                if (shown.isEmpty()) {
                    item {
                        FooterNote(
                            if (state.total == 0) "暂无可测模型" else "当前筛选下无记录",
                            Modifier.padding(top = 12.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ProbeResultRow(
    item: ModelProbeItem,
    first: Boolean,
    isMain: Boolean = false,
    onSetMain: (() -> Unit)? = null,
) {
    val c = MikaTheme.colors
    Column {
        if (!first) Hairline(start = 16.dp)
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    item.modelId,
                    style = MikaType.BodyStrong.copy(fontFamily = FontFamily.Monospace),
                    color = c.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val sub = buildString {
                    append(item.providerName)
                    item.latencyMs?.let { append(" · ${it}ms") }
                    item.detail?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
                    if (isMain) append(" · 当前主模型")
                }
                Text(
                    sub,
                    Modifier.padding(top = 2.dp),
                    style = MikaType.Caption,
                    color = if (item.status == BatchProbeStatus.Failed) c.bad else c.ink3,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onSetMain != null) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(c.accentSoft)
                        .clickable(onClick = onSetMain)
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                        .testTag("batch-probe-set-main-${item.modelId}"),
                ) {
                    Text("设为主模型", style = MikaType.Caption, color = c.accent)
                }
            } else {
                val (label, tone) = when {
                    isMain && item.status == BatchProbeStatus.Ok -> "主模型" to PillTone.Accent
                    item.status == BatchProbeStatus.Pending -> "等待" to PillTone.Neutral
                    item.status == BatchProbeStatus.Running -> "测试中" to PillTone.Accent
                    item.status == BatchProbeStatus.Ok -> "可用" to PillTone.Ok
                    item.status == BatchProbeStatus.NoTools -> "仅对话" to PillTone.Warn
                    else -> "不可用" to PillTone.Warn
                }
                StatusPill(label, tone)
            }
        }
    }
}
