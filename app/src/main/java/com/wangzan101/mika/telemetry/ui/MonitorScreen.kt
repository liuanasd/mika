package com.wangzan101.mika.telemetry.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.telemetry.RuntimeAuditMonitor
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.GroupLabel
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.PageScaffold
import com.wangzan101.mika.ui.theme.MikaIcons
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

/**
 * 本地运行与资源行为监控页（只读旁路视图，不干扰任何现有任务或聊天流程）。
 * 数据来源：开源 AndroidX JankStats + OpenTelemetry 语义对齐的本地审计日志。
 */
@Composable
fun MonitorScreen(
    monitor: RuntimeAuditMonitor,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val res by monitor.resource.collectAsState()
    val summary by monitor.summary.collectAsState()
    val events by monitor.events.collectAsState()
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    LaunchedEffect(Unit) {
        monitor.sampleNow()
    }

    PageScaffold("运行与资源监控", onBack) {
        Row(
            Modifier.padding(bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MikaButton(
                "立即采样",
                {
                    monitor.sampleNow()
                    Toast.makeText(context, "已刷新实时资源与帧率快照", Toast.LENGTH_SHORT).show()
                },
                Modifier.weight(1f),
                size = ButtonSize.Small,
            )
            MikaButton(
                "复制报告",
                {
                    val cm = context.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("mika-audit-report", monitor.reportText()))
                    Toast.makeText(context, "审计报告已复制到剪贴板", Toast.LENGTH_SHORT).show()
                },
                Modifier.weight(1f),
                kind = ButtonKind.Secondary,
                size = ButtonSize.Small,
            )
            MikaButton(
                "清空日志",
                {
                    monitor.clearLogs()
                    Toast.makeText(context, "已清空本地审计记录", Toast.LENGTH_SHORT).show()
                },
                Modifier.weight(1f),
                kind = ButtonKind.Secondary,
                size = ButtonSize.Small,
            )
        }

        GroupLabel("实时资源与流畅度（AndroidX JankStats）")
        GroupCard {
            ListRow(
                MikaIcons.ListChecks,
                "进程内存",
                subtitle = "Java ${"%.1f".format(res.javaHeapUsedMb)}/${"%.0f".format(res.javaHeapMaxMb)} MB · Native ${"%.1f".format(res.nativeHeapMb)} MB",
                detail = "PSS ${"%.1f".format(res.totalPssMb)} MB（峰值 ${"%.1f".format(summary.peakPssMb)} MB）",
                first = true,
            )
            ListRow(
                MikaIcons.Clock,
                "界面渲染与 AI 控屏帧率",
                subtitle = "总帧 ${res.totalFrames} · 掉帧 ${res.jankFrames}（${"%.1f".format(res.jankPct)}%）",
                detail = "最长单帧 ${"%.1f".format(res.maxFrameMs)} ms · 虚拟屏 ${"%.1f".format(res.displayFps)} fps",
            )
            ListRow(
                MikaIcons.Link,
                "线程与网络流量",
                subtitle = "活跃线程 ${res.threadCount} · 收 ${res.rxKb} KB / 发 ${res.txKb} KB",
                detail = "活跃任务 ${res.activeTasks} · 虚拟屏 ${res.activeVirtualDisplays}",
            )
            val batteryLabel = if (res.batteryPct >= 0) "${res.batteryPct}%${if (res.charging) "（充电中）" else ""}" else "未知"
            ListRow(
                MikaIcons.Clock,
                "电量与温控状态",
                subtitle = "电量 $batteryLabel · 温控 ${res.thermalStatus}",
                detail = if (res.screenInteractive) "屏幕状态：亮屏交互" else "屏幕状态：息屏后台",
            )
        }

        GroupLabel("异常检测（${summary.totalAlerts}）")
        GroupCard {
            if (summary.alerts.isEmpty()) {
                ListRow(
                    MikaIcons.ListChecks,
                    "运行健康，暂无异常告警",
                    subtitle = "已旁路统计 ${summary.totalOps} 条操作行为，不阻塞主任务链路",
                    first = true,
                )
            } else {
                summary.alerts.forEachIndexed { idx, alert ->
                    ListRow(MikaIcons.Clock, alert, first = idx == 0)
                }
            }
        }

        summary.stepTiming?.let { st ->
            GroupLabel("单步四阶段耗时拆解（共 ${st.steps} 步）")
            GroupCard {
                ListRow(
                    MikaIcons.Clock,
                    "感知 ${st.avgPerceiveMs}ms · 模型 ${st.avgLlmMs}ms · 动作 ${st.avgActMs}ms · 等待 ${st.avgWaitMs}ms",
                    subtitle = "单步总耗时 P95：${st.p95TotalMs}ms · 触发截屏视觉步：${st.visionSteps}/${st.steps}",
                    first = true,
                )
            }
        }

        if (summary.modelStats.isNotEmpty()) {
            GroupLabel("模型调用与 TPS 吞吐统计")
            GroupCard {
                summary.modelStats.forEachIndexed { idx, m ->
                    val tpsPart = if (m.avgTps > 0.0 || m.peakTps > 0.0) {
                        " · TPS 均 ${"%.1f".format(m.avgTps)} / 峰 ${"%.1f".format(m.peakTps)} tok/s"
                    } else ""
                    ListRow(
                        MikaIcons.Link,
                        m.model,
                        subtitle = "${m.calls} 次 · 均 ${m.avgLatencyMs}ms / 最慢 ${m.maxLatencyMs}ms$tpsPart",
                        detail = "Tokens: in=${m.totalInputTokens} · out=${m.totalOutputTokens}",
                        first = idx == 0,
                    )
                }
            }
        }

        if (summary.toolStats.isNotEmpty()) {
            GroupLabel("工具操作行为 Top")
            GroupCard {
                summary.toolStats.take(10).forEachIndexed { idx, t ->
                    ListRow(
                        MikaIcons.ListChecks,
                        t.tool,
                        subtitle = "${t.calls} 次（失败 ${t.failures}）· 均 ${t.avgDurationMs}ms / 最慢 ${t.maxDurationMs}ms",
                        first = idx == 0,
                    )
                }
            }
        }

        GroupLabel("最近操作与采样记录（最新 40 条）")
        GroupCard {
            val recent = events.asReversed().take(40)
            if (recent.isEmpty()) {
                ListRow(MikaIcons.Clock, "暂无操作记录", subtitle = "执行任务或点击「立即采样」后将自动记录", first = true)
            } else {
                recent.forEachIndexed { idx, ev ->
                    val ts = runCatching { timeFmt.format(Date(ev.tsMs)) }.getOrDefault("--:--:--")
                    val dur = ev.durationMs?.let { " · ${it}ms" }.orEmpty()
                    val tag = when (ev.status) {
                        "error" -> "[异常]"
                        "warn" -> "[告警]"
                        else -> "[正常]"
                    }
                    val meta = buildString {
                        append("$ts $tag$dur")
                        ev.model?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
                        if (ev.metrics.isNotEmpty()) {
                            val pss = ev.metrics["pss_mb"]
                            val jank = ev.metrics["jank_pct"]
                            val tps = ev.metrics["tps"]
                            val fps = ev.metrics["display_fps"]
                            if (tps != null) append(" · ⚡${tps}tok/s")
                            if (pss != null) append(" · PSS=${pss}MB")
                            if (jank != null) append(" · Jank=${jank}%")
                            if (fps != null && fps > 0.0) append(" · FPS=${fps}")
                        }
                    }
                    ListRow(
                        if (ev.kind == "res") MikaIcons.Clock else MikaIcons.ListChecks,
                        ev.opName,
                        subtitle = meta,
                        detail = ev.detail?.take(120),
                        first = idx == 0,
                    )
                }
            }
        }

        GroupLabel("模型链路一键测速（DNS / TLS / 首包 TTFB）")
        val probeScope = androidx.compose.runtime.rememberCoroutineScope()
        val probing = remember { androidx.compose.runtime.mutableStateOf(false) }
        val probeReport = remember {
            androidx.compose.runtime.mutableStateOf<com.wangzan101.mika.core.net.EndpointLatencyProbe.Report?>(null)
        }
        val activeMainCfg = remember(res.sampledAtMs) {
            runCatching {
                val store = com.wangzan101.mika.settings.ProviderStore.get(context)
                val mainId = store.roles.value.main
                val configs = store.configs.value
                configs.firstOrNull { it.id == mainId } ?: configs.firstOrNull()
            }.getOrNull()
        }
        GroupCard {
            val endpointLabel = activeMainCfg?.let { "${it.name.ifBlank { it.model }} · ${it.baseUrl}" }
                ?: "尚未配置主模型接口"
            val report = probeReport.value
            ListRow(
                MikaIcons.Link,
                if (probing.value) "正在测速（冷建连 + 热复用）…" else "当前主模型链路",
                subtitle = report?.summaryLine() ?: endpointLabel,
                detail = report?.diagnosis
                    ?: "点击下方按钮实测当前接口 DNS/TCP/TLS/首包 TTFB，快速区分「网络慢」还是「模型推理慢」",
                first = true,
            )
            Row(
                Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MikaButton(
                    if (probing.value) "测速中…" else "一键测速当前链路",
                    {
                        val baseUrl = activeMainCfg?.baseUrl.orEmpty()
                        if (baseUrl.isBlank()) {
                            Toast.makeText(context, "请先在设置中配置主模型接口", Toast.LENGTH_SHORT).show()
                            return@MikaButton
                        }
                        if (probing.value) return@MikaButton
                        probing.value = true
                        probeScope.launch {
                            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                com.wangzan101.mika.core.net.EndpointLatencyProbe.probe(
                                    com.wangzan101.mika.settings.ProviderStore.modelHttp,
                                    baseUrl,
                                )
                            }
                            probeReport.value = result
                            probing.value = false
                        }
                    },
                    Modifier.weight(1f),
                    size = ButtonSize.Small,
                )
            }
        }

        GroupLabel("OriginOS / 后台保活与直达能力自检")
        val keepAlive = remember(res.sampledAtMs) { com.wangzan101.mika.settings.OriginOsKeepAliveGuide.inspect(context) }
        val skillCount = remember(res.sampledAtMs) {
            runCatching { com.wangzan101.mika.skills.SqliteSkillStore.shared(context).count() }.getOrDefault(0)
        }
        val intentCount = remember(res.sampledAtMs) {
            runCatching { com.wangzan101.mika.cap.phone.AndroidHotIntentLoader(context).shortcuts().size }.getOrDefault(0)
        }
        val groundingCfg = remember(res.sampledAtMs) {
            com.wangzan101.mika.settings.FeatureFlags.get(context).groundingConfig()
        }
        GroupCard {
            ListRow(
                MikaIcons.ListChecks,
                "后台保活自检（${keepAlive.readyCount}/${keepAlive.totalChecks} 项就绪）",
                subtitle = "电池白名单=${if (keepAlive.ignoringBatteryOpt) "已开" else "待开"} · 悬浮窗=${if (keepAlive.overlayGranted) "已开" else "待开"} · 无障碍=${if (keepAlive.accessibilityAlive) "存活" else "未开"}",
                detail = if (keepAlive.isOriginOsDevice) "检测到 vivo/OriginOS：点此前往电池优化，建议同时在多任务页下拉锁卡" else "点击前往系统电池优化白名单设置",
                first = true,
                onClick = { com.wangzan101.mika.settings.OriginOsKeepAliveGuide.openBatteryOptimization(context) },
            )
            if (keepAlive.isOriginOsDevice) {
                ListRow(
                    MikaIcons.Clock,
                    "OriginOS 后台高耗电允许（防息屏冻结）",
                    subtitle = "点击直达「后台高耗电管理」勾选 Aura",
                    onClick = { com.wangzan101.mika.settings.OriginOsKeepAliveGuide.openOriginOsHighPower(context) },
                )
                ListRow(
                    MikaIcons.Clock,
                    "OriginOS 自启动管理（防重启断联）",
                    subtitle = "点击直达「自启动管理」开启 Aura",
                    onClick = { com.wangzan101.mika.settings.OriginOsKeepAliveGuide.openOriginOsAutostart(context) },
                )
            }
            val pocketPrefs = remember { context.getSharedPreferences(com.wangzan101.mika.pocket.PocketGuardManager.PREFS, android.content.Context.MODE_PRIVATE) }
            val pocketEnabled = remember(res.sampledAtMs) { pocketPrefs.getBoolean(com.wangzan101.mika.pocket.PocketGuardManager.ENABLED, false) }
            val sensorsOk = remember { com.wangzan101.mika.pocket.PocketGuardManager.sensorsAvailable(context) }
            ListRow(
                MikaIcons.ListChecks,
                "口袋防误触保护（${if (pocketEnabled) "已开启" else "未开启"}）",
                subtitle = if (sensorsOk) "移开遮挡 0.6s 自动解除 · 口袋极暗省电 · 单手右滑 45% 秒退" else "设备缺少距离/光线传感器",
                detail = "点击一键切换开关（后台跑任务期间生效）",
                onClick = {
                    val next = !pocketPrefs.getBoolean(com.wangzan101.mika.pocket.PocketGuardManager.ENABLED, false)
                    pocketPrefs.edit().putBoolean(com.wangzan101.mika.pocket.PocketGuardManager.ENABLED, next).apply()
                    monitor.sampleNow()
                    Toast.makeText(context, if (next) "已开启 Aura 口袋防误触" else "已关闭 Aura 口袋防误触", Toast.LENGTH_SHORT).show()
                },
            )
            ListRow(
                MikaIcons.Link,
                "本地技能库 / Intent 直达 / 视觉定位双栈",
                subtitle = "SQLite 技能：$skillCount 条 · 热更新直达：$intentCount 条",
                detail = if (groundingCfg.isConfigured) "视觉定位模型：${groundingCfg.model}" else "视觉定位模型：未单独配置（自动零报错回退主规划模型）",
            )
        }

        GroupLabel("自定义语音启动软件（C++ sherpa-onnx 离线直达）")
        val voiceLauncher = remember { com.wangzan101.mika.voice.launcher.AndroidVoiceAppLauncher(context) }
        val wakeRunning by com.wangzan101.mika.voice.launcher.VoiceWakeListener.running.collectAsState()
        val lastHeard by com.wangzan101.mika.voice.launcher.VoiceWakeListener.lastHeard.collectAsState()
        val voiceRefresh = remember { androidx.compose.runtime.mutableIntStateOf(0) }
        val showAddRuleDialog = remember { androidx.compose.runtime.mutableStateOf(false) }
        val voiceRules = remember(voiceRefresh.intValue, res.sampledAtMs) { voiceLauncher.loadRules() }
        val wakePrefix = remember(voiceRefresh.intValue) { voiceLauncher.wakePrefix() }

        GroupCard {
            ListRow(
                MikaIcons.Clock,
                "离线语音唤醒监听（${if (wakeRunning) "监听中" else "未开启"}）",
                subtitle = "唤醒前缀：「$wakePrefix」· 悬浮胶囊语音也支持 0 延迟秒开（免大模型）",
                detail = lastHeard?.let { "最近识别：$it" } ?: "静音期近零耗电；点击一键开启/关闭离线语音启动",
                first = true,
                onClick = {
                    if (wakeRunning) {
                        com.wangzan101.mika.voice.launcher.VoiceWakeListener.stop(context)
                        Toast.makeText(context, "已停止离线语音唤醒监听", Toast.LENGTH_SHORT).show()
                    } else {
                        val err = com.wangzan101.mika.voice.launcher.VoiceWakeListener.start(context)
                        Toast.makeText(context, err ?: "已开启离线语音启动（说「$wakePrefix 打开微信」）", Toast.LENGTH_SHORT).show()
                    }
                    voiceRefresh.intValue++
                },
            )
            ListRow(
                MikaIcons.ListChecks,
                "新增自定义语音启动词（当前 ${voiceRules.size} 条）",
                subtitle = voiceRules.take(4).joinToString(" · ") { "${it.triggers.firstOrNull().orEmpty()}→${it.appLabel}" },
                detail = "点击添加自定义唤醒词/语音口令映射任意已安装软件",
                onClick = { showAddRuleDialog.value = true },
            )
        }

        if (showAddRuleDialog.value) {
            val installedApps = remember {
                runCatching { com.wangzan101.mika.cap.phone.a11y.launchableApps(context.packageManager, context.packageName) }
                    .getOrDefault(emptyList())
            }
            val triggerInput = remember { androidx.compose.runtime.mutableStateOf("") }
            val appQuery = remember { androidx.compose.runtime.mutableStateOf("") }
            val prefixInput = remember { androidx.compose.runtime.mutableStateOf(wakePrefix) }
            val selectedPkg = remember { androidx.compose.runtime.mutableStateOf(installedApps.firstOrNull()) }
            val filteredApps = remember(appQuery.value, installedApps) {
                val q = appQuery.value.trim().lowercase()
                if (q.isEmpty()) installedApps.take(6)
                else installedApps.filter { it.second.lowercase().contains(q) || it.first.lowercase().contains(q) }.take(6)
            }
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { showAddRuleDialog.value = false },
                title = { androidx.compose.material3.Text("自定义语音启动规则") },
                text = {
                    androidx.compose.foundation.layout.Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        androidx.compose.material3.OutlinedTextField(
                            value = prefixInput.value,
                            onValueChange = { prefixInput.value = it },
                            label = { androidx.compose.material3.Text("离线唤醒前缀（如：小极光）") },
                            singleLine = true,
                        )
                        androidx.compose.material3.OutlinedTextField(
                            value = triggerInput.value,
                            onValueChange = { triggerInput.value = it },
                            label = { androidx.compose.material3.Text("语音触发词（如：启动老板 / 听歌）") },
                            singleLine = true,
                        )
                        androidx.compose.material3.OutlinedTextField(
                            value = appQuery.value,
                            onValueChange = { appQuery.value = it },
                            label = { androidx.compose.material3.Text("搜索目标软件（已选：${selectedPkg.value?.second ?: "无"}）") },
                            singleLine = true,
                        )
                        filteredApps.forEach { pair ->
                            val picked = selectedPkg.value?.first == pair.first
                            MikaButton(
                                if (picked) "✓ ${pair.second}" else pair.second,
                                { selectedPkg.value = pair },
                                kind = if (picked) ButtonKind.Primary else ButtonKind.Secondary,
                                size = ButtonSize.Small,
                            )
                        }
                    }
                },
                confirmButton = {
                    MikaButton(
                        "保存规则",
                        {
                            voiceLauncher.setWakePrefix(prefixInput.value)
                            val target = selectedPkg.value
                            if (triggerInput.value.isNotBlank() && target != null) {
                                voiceLauncher.addOrUpdateRule(triggerInput.value, target.first, target.second)
                                Toast.makeText(context, "已保存：「${triggerInput.value.trim()}」→ ${target.second}", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(context, "已更新唤醒前缀：「${voiceLauncher.wakePrefix()}」", Toast.LENGTH_SHORT).show()
                            }
                            voiceRefresh.intValue++
                            showAddRuleDialog.value = false
                        },
                        size = ButtonSize.Small,
                    )
                },
                dismissButton = {
                    MikaButton(
                        "取消",
                        { showAddRuleDialog.value = false },
                        kind = ButtonKind.Secondary,
                        size = ButtonSize.Small,
                    )
                },
            )
        }

        GroupLabel("内置监控脚本与日志文件")
        GroupCard {
            ListRow(
                MikaIcons.Link,
                "内置 Python 监控脚本（stdlib-only）",
                subtitle = monitor.scriptFile.absolutePath,
                detail = "支持本机沙箱直接运行或电脑端 `python mika_audit_monitor.py --adb` 远程巡检",
                first = true,
            )
            ListRow(
                MikaIcons.ListChecks,
                "滚动审计日志（NDJSON，2 MiB 自动轮转）",
                subtitle = monitor.store.logFile.absolutePath,
            )
        }
    }
}
