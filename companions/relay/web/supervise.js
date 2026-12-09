"use strict";

const $ = id => document.getElementById(id);
const login = $("login");
const loginForm = $("login-form");
const tokenInput = $("token");
const loginError = $("login-error");
const app = $("app");
const topSub = $("top-sub");
const onlineDot = $("online");
const statusBadge = $("status-badge");
const wakeBanner = $("wake-banner");
const cursorBadge = $("cursor-badge");
const systemStatus = $("system-status");
const modelSelect = $("model-select");
const toolToggles = $("tool-toggles");
const runningList = $("running-list");
const runningCount = $("running-count");
const convList = $("conv-list");
const newConvSelect = $("new-conv-select");
const detailTitle = $("detail-title");
const taskSummary = $("task-summary");
const approvalBox = $("pending-approval");
let currentApproval = null;
let approvalExpiry = null;
const convTurns = $("conv-turns");
const guidancesBox = $("guidances");
const evidenceBox = $("evidence");
const eventsBox = $("events-box");
const answerForm = $("answer-form");
const answerPrompt = $("answer-prompt");
const guidanceMsg = $("g-msg");
const planMsg = $("plan-msg");
const createMsg = $("create-msg");
const acceptMsg = $("accept-msg");
const acceptanceStatus = $("acceptance-status");
const alertBox = $("supervisor-alert");
const alertTitle = $("supervisor-alert-title");
const alertDetail = $("supervisor-alert-detail");
const notificationStatus = $("notification-status");
const ordinaryTitle = document.title;
const alertLabels = new Map([
  ["TASK_STUCK", "任务卡住"], ["REPEATED_FAILURE", "任务连续失败"],
  ["APPROVAL_REQUIRED", "等待手机审批"], ["SECURITY_RISK", "出现安全提示"],
  ["WORKER_DISCONNECTED", "执行设备断开"], ["TEST_FAILED", "测试失败"],
  ["ACCEPTANCE_FAILED", "验收不通过"],
]);

let mode = "full";
let selectedTaskId = null;
let selectedConvId = null;
let lastSeq = 0;
let pollTimer = null;
let pendingGuidanceId = null;
let globalPaused = false;
let recentEvents = [];
let refreshInFlight = null;
let refreshQueued = false;
let sessionEpoch = 0;
let seenAlerts = new Set();
let firstOverview = true;
let connectedOnce = false;
let offlineEpisode = 0;
let connectionDown = false;

// Reuse the signed-in same-origin control session; never store its credentials.
const JOB_WATCH_MAX = 6;
const JOB_WATCH_GOAL = "【自动续筛｜只读】接着「三省实习海投」上一轮的城市与关键词检查点继续，搜索安徽、江苏、广东 C/C++、Qt、Linux、测试开发、软件测试及运维实习。在校本科或2027届，嵌入式非必需。换还没筛完的城市和关键词。只用官方 BOSS App 读职位，按公司＋岗位＋城市筛重，并跳过已联系或状态不明的记录。只整理新候选和下一检查点，不点「立即沟通」，不发消息、资料或简历，不修改账号或设置。碰到验证、限流、风控、应用异常或无法读取则停止并准确记录。没有新岗位就说明，不重复原列表。";
const JOB_WATCH_SIGNAL = /验证码|人机验证|限流|风控|环境异常|账号异常|账户异常|设备异常|429|captcha|rate.?limit/i;
let jobWatch = null;
let manualLaunchPending = false;

function jobWatchStatus(message) {
  $("job-watch-status").textContent = message;
}

function stopJobWatch(message) {
  jobWatch = null;
  jobWatchStatus(message || "已关闭；不会再启动下一轮。");
}

function jobWatchMayStart(task, conversation) {
  return task?.task_id === conversation && task.status === "done"
    && Number.isSafeInteger(task.state_version) && task.state_version > 0
    && task.needs_phone_approval === false && task.retry_halted === false
    && Array.isArray(task.blockers) && task.blockers.length === 0
    && ["none", "ready_to_finish"].includes(task.wake?.reason)
    && !JOB_WATCH_SIGNAL.test([task.current_activity, task.wake?.detail].filter(Boolean).join(" "));
}

async function tickJobWatch(overview, epoch) {
  const w = jobWatch;
  if (!w || w.epoch !== epoch || manualLaunchPending) return;
  if (overview.global_paused !== false) return stopJobWatch("全局暂停或状态不明，已关闭续跑。");
  if (!Array.isArray(overview.running) || !Array.isArray(overview.models) || !Array.isArray(overview.conversations)
      || !overview.models.some(m => m.config_id === w.model && m.model === "cn:hy4flash-free")
      || !overview.conversations.some(c => c.conversation_id === w.conversation && c.title === "三省实习海投")) {
    return stopJobWatch("找岗对话、模型或运行状态无法核实，已关闭续跑。");
  }
  if (overview.running.length) {
    if (overview.running.some(t => t.task_id === w.conversation || t.conversation_id === w.conversation)) {
      w.awaitingRunning = false;
    }
    return;
  }
  if (w.awaitingRunning) return;
  try {
    await navigator.locks.request("mika-job-watch:" + w.conversation, { ifAvailable: true }, async lock => {
      if (!lock || jobWatch !== w || manualLaunchPending) return;
      const detail = await apiRead("/supervise/api/task?id=" + encodeURIComponent(w.conversation));
      if (jobWatch !== w || manualLaunchPending || sessionEpoch !== epoch) return;
      if (detail.status !== 200 || !jobWatchMayStart(detail.data, w.conversation)) {
        return stopJobWatch("未确认任务正常结束，或有熔断/审批/风控信号；没有启动。");
      }
      const version = detail.data.state_version;
      if (w.lastVersion === version) return;
      const key = "mika-job-watch-version:" + w.conversation;
      const previous = localStorage.getItem(key);
      if (previous !== null && version <= Number(previous)) {
        return stopJobWatch("此结束状态已提交过，或版本倒退；请核对任务后再开启。");
      }
      if (w.count >= JOB_WATCH_MAX) return stopJobWatch("达到本次开启的 6 轮上限，已关闭。");
      // Record before sending; a lost response must not cause a second dispatch.
      localStorage.setItem(key, String(version));
      w.lastVersion = version;
      const ctl = new AbortController();
      const timeout = setTimeout(() => ctl.abort(), READ_TIMEOUT_MS);
      let result;
      try {
        result = await apiJson("/supervise/api/tasks", {
          method: "POST", signal: ctl.signal, headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            conversation_id: w.conversation, model_config_id: w.model, task_type: "research",
            goal: JOB_WATCH_GOAL, request_id: "jobwatch-" + w.conversation + "-" + version,
          }),
        });
      } finally { clearTimeout(timeout); }
      if (jobWatch !== w) return;
      if (![200, 201].includes(result.status) || result.data.conversation_id !== w.conversation || !result.data.task_id) {
        return stopJobWatch("启动失败或回执不完整；请核对，不自动重试。");
      }
      w.count++;
      w.awaitingRunning = true;
      jobWatchStatus("已接续第 " + w.count + " 轮；只筛选，不发起沟通。");
    });
  } catch {
    if (jobWatch === w) stopJobWatch("续跑检查失败或回执超时；请核对，不自动重试。");
  }
}

function dismissAlert() {
  alertBox.hidden = true;
  alertTitle.textContent = "";
  alertDetail.textContent = "";
  document.title = ordinaryTitle;
}

function raiseAlert(key, label, detail) {
  if (seenAlerts.has(key)) return;
  seenAlerts.add(key);
  if (seenAlerts.size > 300) seenAlerts.delete(seenAlerts.values().next().value);
  alertTitle.textContent = label;
  alertDetail.textContent = String(detail || "请打开监督页查看详情").slice(0, 260);
  alertBox.hidden = false;
  document.title = `⚠ ${label} · ${ordinaryTitle}`;
  // Never include chat text, candidate names, task IDs or diagnostics in OS previews.
  if (typeof Notification === "function" && Notification.permission === "granted") {
    try { new Notification("Mika 需要关注", { body: label, tag: "mika-supervisor-alert" }); }
    catch { /* Some mobile browsers only permit notifications from a service worker. */ }
  }
}

function setConnectionStatus(online) {
  if (online) {
    connectedOnce = true;
    connectionDown = false;
  } else if (connectedOnce && !connectionDown) {
    connectionDown = true;
    raiseAlert(`offline:${++offlineEpisode}`, "手机连接中断");
  }
}

function el(tag, className, text) {
  const n = document.createElement(tag);
  if (className) n.className = className;
  if (text !== undefined && text !== null) n.textContent = String(text);
  return n;
}

function makeId(prefix) {
  if (window.crypto && window.crypto.randomUUID) return prefix + "-" + window.crypto.randomUUID().slice(0, 12);
  return prefix + "-" + Date.now().toString(36) + "-" + Math.random().toString(36).slice(2, 8);
}

async function apiJson(path, options) {
  const res = await fetch(path, Object.assign({ credentials: "same-origin", cache: "no-store" }, options));
  const data = await res.json().catch(() => ({}));
  return { status: res.status, data };
}

const READ_TIMEOUT_MS = 12000;
function apiRead(path) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), READ_TIMEOUT_MS);
  return apiJson(path, { signal: controller.signal }).finally(() => clearTimeout(timer));
}

function showLogin(message) {
  renderApproval(null);
  resetWorkflowEditor(false);
  stopJobWatch("未登录，续跑已关闭。");
  sessionEpoch += 1;
  refreshQueued = false;
  dismissAlert();
  if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
  login.hidden = false;
  app.hidden = true;
  if (message) {
    loginError.textContent = message;
    loginError.hidden = false;
  } else {
    loginError.hidden = true;
  }
}

function showApp(sess) {
  sessionEpoch += 1;
  mode = sess.mode || "full";
  resetWorkflowEditor(mode === "full");
  selectedTaskId = sess.task_id || null;
  selectedConvId = null;
  lastSeq = 0;
  recentEvents = [];
  seenAlerts = new Set();
  firstOverview = true;
  connectedOnce = false;
  connectionDown = false;
  offlineEpisode = 0;
  dismissAlert();
  eventsBox.replaceChildren();
  login.hidden = true;
  app.hidden = false;
  topSub.textContent = `模式: ${mode}${sess.task_id ? " · task=" + sess.task_id : ""}`;
  refreshAll();
  if (!pollTimer) pollTimer = setInterval(refreshAll, 4000);
}

async function checkSession() {
  const { status, data } = await apiJson("/supervise/session");
  if (status === 200 && data.connected) showApp(data);
  else showLogin();
}

function renderLines(target, rows) {
  target.replaceChildren();
  rows.forEach(([title, body]) => {
    const card = el("div", "run-card");
    card.appendChild(el("div", "label", title));
    card.appendChild(el("div", "run-question", body));
    target.appendChild(card);
  });
}

const approvalReasons = Object.freeze({
  PAYMENT: "付款或转账", CREDENTIAL: "口令或验证码", PROTECTED_SCREEN: "系统防截屏",
  DESTRUCTIVE: "删除或有损变更", ACCOUNT_SECURITY: "账号安全变更", OUTBOUND_BULK: "批量发送",
});

function renderApproval(task) {
  const a = mode === "full" ? task?.pending_approval : null;
  const target = a && task.task_id === selectedTaskId && a.expires_at_ms > Date.now() ? task.task_id : null;
  const identity = target ? [target, a.run_id, a.pending_id, a.action_digest].join(":") : null;
  if (currentApproval?.identity === identity) return;
  clearTimeout(approvalExpiry);
  currentApproval = null;
  approvalBox.replaceChildren();
  approvalBox.hidden = true;
  if (!identity) return;
  const active = { identity, target };
  currentApproval = active;
  approvalExpiry = setTimeout(() => {
    if (currentApproval === active) renderApproval(null);
  }, Math.min(300000, Math.max(0, a.expires_at_ms - Date.now())));
  approvalBox.hidden = false;
  approvalBox.appendChild(el("h3", "label", "敏感操作等待人工处理"));
  approvalBox.appendChild(el("p", "note", approvalReasons[a.reason] || a.reason));
  approvalBox.appendChild(el("p", "note", a.approve_original
    ? "放行只授权这一操作。手机会重新核对页面；页面变了就重新观察，不重放。"
    : "请在手机自行处理。继续只会观察当前页面，不会执行原操作。"));
  const msg = el("p", "note", "");
  msg.setAttribute("role", "status");
  const img = document.createElement("img");
  img.className = "approval-preview-image";
  img.alt = "本次待审批操作的脱敏预览";
  img.hidden = true;
  const key = { pending_id: a.pending_id, run_id: a.run_id, action_digest: a.action_digest };
  const approve = el("button", "primary", a.approve_original ? "放行本次操作" : "已自行处理，继续观察");
  const cancel = el("button", "ghost", "取消本次任务");
  approve.type = cancel.type = "button";
  const buttons = el("div", "supervise-approval-actions");
  if (a.can_preview) {
    const preview = el("button", "ghost", "查看脱敏预览");
    preview.type = "button";
    preview.addEventListener("click", async event => {
      if (!event.isTrusted || currentApproval !== active || preview.disabled || active.deciding) return;
      preview.disabled = true;
      msg.textContent = "正在读取手机端脱敏预览…";
      try {
        const { status, data } = await sendTaskAction("approval-preview", key, active.target);
        if (currentApproval !== active || active.deciding) return;
        const bytes = data.image_base64;
        if (status !== 200 || data.mime !== "image/png" || typeof bytes !== "string" ||
            !bytes.length || bytes.length > 524288 || !/^[A-Za-z0-9+/]+={0,2}$/.test(bytes)) {
          msg.textContent = "当前无法安全提供预览。";
          return;
        }
        img.src = "data:image/png;base64," + bytes;
        img.hidden = false;
        msg.textContent = "该预览仅用于此次决策，敏感控件已遮挡。";
      } catch (_) {
        if (currentApproval === active) msg.textContent = "预览请求失败。";
      } finally {
        if (currentApproval === active) preview.disabled = false;
      }
    });
    buttons.appendChild(preview);
  }
  const decide = async (event, decision) => {
    if (!event.isTrusted || currentApproval !== active || approve.disabled) return;
    if (!window.confirm(decision === "cancel" ? "确认取消当前任务？" : a.approve_original
        ? "确认仅放行这一次原操作？" : "确认自行处理后恢复观察？")) return;
    if (currentApproval !== active) return;
    active.deciding = true;
    approve.disabled = cancel.disabled = true;
    img.removeAttribute("src");
    img.hidden = true;
    msg.textContent = "正在提交…";
    try {
      const { status, data } = await sendTaskAction("approval-decision", { ...key, decision }, active.target);
      if (currentApproval !== active) return;
      msg.textContent = status === 200 && data.ok
        ? "决定已提交，等待手机复核。"
        : data.error?.message || "决定未确认，请先刷新核对，勿重复提交。";
    } catch (_) {
      if (currentApproval === active) msg.textContent = "结果未知，请刷新核对，勿重复提交。";
    }
    if (currentApproval === active) refreshAll();
  };
  approve.addEventListener("click", event => decide(event, "continue"));
  cancel.addEventListener("click", event => decide(event, "cancel"));
  buttons.append(approve, cancel);
  approvalBox.append(buttons, msg, img);
}

function renderTaskDetail(t) {
  renderApproval(t);
  if (!t) return;
  detailTitle.textContent = t.goal || t.task_id;
  statusBadge.textContent = `${t.status || "-"} (step ${t.current_step ?? 0}, v${t.state_version ?? 0})`;
  const wake = t.wake || {};
  const awaitingUnlock = (wake.reason === "stuck" || wake.reason === "approval_needed") && wake.detail === "waiting_unlock";
  if (t.status === "failed" || wake.reason === "stuck" || wake.reason === "approval_needed") {
    const kind = t.status === "failed" ? "failed" : awaitingUnlock ? "waiting_unlock" : wake.reason;
    const label = kind === "waiting_unlock" ? "等待手机解锁" : kind === "failed" ? "任务失败，已停止" : kind === "stuck" ? "任务卡住" : "等待手机审批";
    const eventAlreadyShown = recentEvents.some(ev => ev.task_id === t.task_id && ev.state_version === t.state_version && alertLabels.get(ev.type) === label && seenAlerts.has(`event:${ev.seq}`));
    if (!eventAlreadyShown) raiseAlert(`task:${t.task_id}:${kind}:${kind === "failed" ? "terminal" : kind === "waiting_unlock" ? t.current_step ?? 0 : t.state_version ?? 0}`, label, awaitingUnlock ? "请通过手机系统解锁后继续" : wake.detail || t.current_activity);
  }
  const stopped = { failed: "任务失败，已停止", cancelled: "任务已停止", done: "任务已结束" }[t.status];
  const waiting = { paused: "任务已暂停", verifying: "等待验收", queued: "任务排队中", waiting_for_answer: "等待回复", waiting_on_phone: "等待手机操作" }[t.status];
  const attention = wake.should_wake ? `需关注: ${wake.reason || "待核对"}${wake.detail ? " · " + wake.detail : ""}` : "";
  wakeBanner.textContent = !stopped && awaitingUnlock ? "等待手机解锁" : stopped || waiting
    ? [stopped || waiting, attention].filter(Boolean).join(" · ")
    : attention || (t.status === "running" ? `正在运行 (${wake.mode || "pull_on_page"})` : "等待状态更新");

  const cp = t.latest_checkpoint ? `cp#${t.latest_checkpoint.attempt} step=${t.latest_checkpoint.step}` : "暂无";
  const strat = t.strategy ? `${t.strategy.task_type} (v${t.strategy.version}: ${t.strategy.reason})` : "-";
  renderLines(taskSummary, [
    ["任务 ID / 策略", `${t.task_id} · ${strat}`],
    ["目标", t.goal || "-"],
    ["当前进展", t.current_activity || "-"],
    ["已完成事项", (t.completed_items && t.completed_items.length) ? t.completed_items.join("；") : "暂无"],
    ["阻塞项", (t.blockers && t.blockers.length) ? t.blockers.join("；") : "无"],
    ["最新检查点 / 重试", `${cp} · 已重试 ${t.retry_attempts || 0}/3 次${t.retry_halted ? "（已熔断等待处理）" : ""}`],
  ]);

  if (t.status === "waiting_for_answer" && (t.blockers || []).length) {
    answerForm.hidden = false;
    answerPrompt.textContent = t.blockers[0];
  } else {
    answerForm.hidden = true;
  }

  if (t.acceptance) {
    const miss = (t.acceptance.missing_evidence || []).join("；");
    acceptanceStatus.textContent = `当前验收状态：${t.acceptance.status} · ${t.acceptance.note || ""}${miss ? " · 缺失: " + miss : ""}`;
  }

  if (t.plan) {
    if (!$("plan-type").value) $("plan-type").value = t.plan.task_type || "";
    if (!$("plan-route").value) $("plan-route").value = (t.plan.route || []).join("\n");
    if (!$("plan-checkpoints").value) $("plan-checkpoints").value = (t.plan.checkpoints || []).join("\n");
    if (!$("plan-criteria").value) $("plan-criteria").value = (t.plan.acceptance_criteria || []).join("\n");
  }

  guidancesBox.replaceChildren();
  (t.guidances || []).slice().reverse().forEach(g => {
    const badge = g.course_correction_succeeded
      ? "纠偏成功（已执行）"
      : (g.state === "joined" ? "已入上下文（待执行）" : (g.state === "not_applied" ? "未生效" : "已接收"));
    const card = el("div", "run-card");
    card.appendChild(el("div", "label", `#${g.guidance_id} · ${badge}`));
    card.appendChild(el("div", null, `下一步: ${g.next_step}`));
    if (g.evidence) card.appendChild(el("div", "sub", `执行证据: ${g.evidence}`));
    guidancesBox.appendChild(card);
  });

  evidenceBox.replaceChildren();
  (t.evidence || []).slice().reverse().forEach(ev => {
    const card = el("div", "run-card");
    card.appendChild(el("div", "label", `${ev.kind} · ${ev.label}`));
    card.appendChild(el("div", "run-progress", ev.summary));
    evidenceBox.appendChild(card);
  });
}

function appendEvents(events) {
  if (!events || !events.length) return;
  if (!firstOverview) for (const e of events) {
    const label = alertLabels.get(e.type);
    if (label && e.seq != null) raiseAlert(`event:${e.seq}`, label, e.summary);
  }
  recentEvents = recentEvents.concat(events).slice(-30);
  eventsBox.replaceChildren();
  recentEvents.slice().reverse().forEach(ev => {
    const card = el("div", "run-card");
    card.appendChild(el("div", "label", `#${ev.seq} ${ev.type} [${ev.severity}]${ev.repeat_count > 1 ? " ×" + ev.repeat_count : ""}`));
    card.appendChild(el("div", "run-progress", `${ev.task_id} (${ev.phase}): ${ev.summary}`));
    eventsBox.appendChild(card);
  });
}

function refreshAll() {
  if (refreshInFlight) {
    refreshQueued = true;
    return refreshInFlight;
  }
  refreshInFlight = (async () => {
    do {
      refreshQueued = false;
      const epoch = sessionEpoch;
      try {
        await refreshSnapshot(epoch);
      } catch {
        if (epoch === sessionEpoch && !app.hidden) {
          onlineDot.classList.add("off");
          setConnectionStatus(false);
          if (jobWatch) stopJobWatch("连接中断，续跑已关闭。");
          (mode === "scoped" ? wakeBanner : systemStatus).textContent = "刷新失败，等待重新连接";
        }
      }
    } while (refreshQueued && !app.hidden);
  })().finally(() => { refreshInFlight = null; });
  return refreshInFlight;
}

async function refreshSnapshot(epoch) {
  if (mode === "scoped") {
    const { status, data } = await apiRead("/supervise/api/task");
    if (epoch !== sessionEpoch) return;
    if (status === 401) return showLogin("授权已撤销或会话失效，请重新登录。");
    if (status !== 200) {
      onlineDot.classList.add("off");
      setConnectionStatus(false);
      wakeBanner.textContent = `暂不可达 (${data.error?.code || status})`;
      return;
    }
    onlineDot.classList.remove("off");
    setConnectionStatus(true);
    renderTaskDetail(data);
    return;
  }

  const { status, data } = await apiRead(`/supervise/api/overview?since_seq=${lastSeq}`);
  if (epoch !== sessionEpoch) return;
  if (status === 401) return showLogin("手机已关闭远程控制或撤销授权，会话已失效。");
  if (status !== 200) {
    onlineDot.classList.add("off");
    setConnectionStatus(false);
    if (jobWatch) stopJobWatch("手机离线，续跑已关闭。");
    systemStatus.textContent = `手机离线或重连中 (${data.error?.code || status})，会话已保留，手机上线自动恢复`;
    return;
  }
  onlineDot.classList.remove("off");
  setConnectionStatus(true);
  globalPaused = !!data.global_paused;
  $("global-pause-btn").textContent = globalPaused ? "恢复全局运行" : "全局暂停";
  lastSeq = data.latest_event_seq || lastSeq;
  cursorBadge.textContent = `seq=${lastSeq}`;
  const activeModel = data.active_main_model ? `${data.active_main_model.provider_name} / ${data.active_main_model.model}` : "未设置";
  systemStatus.textContent = `手机在线 · 版本 ${data.server_version || "-"} · 主模型: ${activeModel}${globalPaused ? " · [全局暂停中]" : ""}`;

  // Models dropdown (preserve selection)
  const prevModel = modelSelect.value;
  modelSelect.replaceChildren();
  (data.models || []).forEach(m => {
    const opt = el("option", null, `${m.provider_name} / ${m.model}${m.is_default_main ? " [当前主]" : ""}`);
    opt.value = m.config_id;
    modelSelect.appendChild(opt);
  });
  if (prevModel && Array.from(modelSelect.options).some(o => o.value === prevModel)) {
    modelSelect.value = prevModel;
  } else if (data.active_main_model) {
    modelSelect.value = data.active_main_model.config_id;
  }

  // Safe tools quick toggles
  toolToggles.replaceChildren();
  (data.tools || []).filter(t => t.choices && t.choices.length).forEach(tool => {
    const btn = el("button", "option", `${tool.description}: ${tool.current_value}`);
    btn.type = "button";
    btn.addEventListener("click", async () => {
      const idx = tool.choices.indexOf(tool.current_value);
      const nextVal = tool.choices[(idx + 1) % tool.choices.length];
      await apiJson("/supervise/api/tools", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ key: tool.key, value: nextVal }),
      });
      refreshAll();
    });
    toolToggles.appendChild(btn);
  });

  // Running tasks
  const running = data.running || [];
  runningCount.textContent = String(running.length);
  runningList.replaceChildren();
  running.forEach(t => {
    const card = el("button", "conversation" + (selectedTaskId === t.task_id ? " active" : ""));
    card.type = "button";
    const copy = el("div", "copy");
    copy.appendChild(el("div", "title", t.goal || t.task_id));
    copy.appendChild(el("div", "meta", `${t.status} · step ${t.current_step}${t.needs_phone_approval ? " · 需手机审批" : ""}`));
    card.appendChild(copy);
    card.addEventListener("click", () => selectTarget(t.task_id, t.conversation_id || t.task_id));
    runningList.appendChild(card);
  });

  // Conversations
  const prevConvPick = newConvSelect.value;
  newConvSelect.replaceChildren();
  const blankOpt = el("option", null, "新建独立对话");
  blankOpt.value = "";
  newConvSelect.appendChild(blankOpt);

  convList.replaceChildren();
  (data.conversations || []).forEach(c => {
    const opt = el("option", null, `${c.title || c.conversation_id} (${c.turn_count}轮)`);
    opt.value = c.conversation_id;
    newConvSelect.appendChild(opt);

    const card = el("button", "conversation" + (selectedConvId === c.conversation_id ? " active" : ""));
    card.type = "button";
    const copy = el("div", "copy");
    copy.appendChild(el("div", "title", c.title || c.conversation_id));
    copy.appendChild(el("div", "meta", `${c.turn_count} 轮${c.active_task_status ? " · " + c.active_task_status : ""}`));
    card.appendChild(copy);
    card.addEventListener("click", () => selectTarget(c.conversation_id, c.conversation_id));
    convList.appendChild(card);
  });
  if (prevConvPick) newConvSelect.value = prevConvPick;
  if (jobWatch) await tickJobWatch(data, epoch);
  if (epoch !== sessionEpoch) return;

  appendEvents(data.events);
  firstOverview = false;

  if (!selectedTaskId && running.length) {
    selectedTaskId = running[0].task_id;
    selectedConvId = running[0].conversation_id || running[0].task_id;
  } else if (!selectedTaskId && (data.conversations || []).length) {
    selectedConvId = data.conversations[0].conversation_id;
    selectedTaskId = selectedConvId;
  }

  const taskId = selectedTaskId;
  const convId = selectedConvId;
  if (taskId) {
    const detail = await apiRead(`/supervise/api/task?id=${encodeURIComponent(taskId)}&since_seq=0`);
    if (epoch !== sessionEpoch || selectedTaskId !== taskId || selectedConvId !== convId) return;
    if (detail.status === 200) renderTaskDetail(detail.data);
    else renderApproval(null);
  }
  if (convId) {
    const convRes = await apiRead(`/supervise/api/conversation?id=${encodeURIComponent(convId)}`);
    if (epoch !== sessionEpoch || selectedTaskId !== taskId || selectedConvId !== convId) return;
    if (convRes.status === 200) {
      convTurns.replaceChildren();
      (convRes.data.turns || []).forEach(turn => {
        const card = el("div", "run-card");
        card.appendChild(el("div", "label", `#${turn.index + 1} 用户 · 状态 ${turn.status}`));
        card.appendChild(el("div", "run-question", turn.user_text));
        card.appendChild(el("div", "run-progress", `结果: ${turn.outcome || "(无)"}`));
        if ((turn.steers || []).length) {
          card.appendChild(el("div", "sub", `中途指导: ${turn.steers.join(" | ")}`));
        }
        convTurns.appendChild(card);
      });
    }
  }
}

function selectTarget(taskId, convId) {
  if (taskId !== selectedTaskId) renderApproval(null);
  selectedTaskId = taskId;
  selectedConvId = convId || taskId;
  refreshAll();
}

async function sendTaskAction(action, payload, taskId = selectedTaskId) {
  if (!taskId) return alert("请先从左侧选择一个任务或对话");
  if (mode === "scoped") {
    if (action === "plan") {
      return apiJson("/supervise/api/plan", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(payload) });
    }
    if (action === "steer") {
      return apiJson("/supervise/api/guidance", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(payload) });
    }
    return { status: 403, data: { error: { message: "单任务只读监督模式不支持该控制动作" } } };
  }
  return apiJson("/supervise/api/task-action", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ task_id: taskId, action, payload: payload || {} }),
  });
}

loginForm.addEventListener("submit", async e => {
  e.preventDefault();
  const token = tokenInput.value.trim();
  if (!token) return;
  const { status, data } = await apiJson("/supervise/login", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({ token }).toString(),
  });
  tokenInput.value = "";
  if (status === 200 && data.connected) showApp(data);
  else showLogin(data.error?.message || "授权令牌无效、手机离线或远程 AI 控制未开启。");
});

$("logout").addEventListener("click", async () => {
  if (jobWatch) stopJobWatch();
  await apiJson("/supervise/logout", { method: "POST" });
  showLogin();
});

$("refresh-now").addEventListener("click", refreshAll);
$("ack-supervisor-alert").addEventListener("click", dismissAlert);
$("enable-alerts").addEventListener("click", async () => {
  notificationStatus.hidden = false;
  if (typeof Notification !== "function") {
    notificationStatus.textContent = "此浏览器不支持系统提醒，网页内提醒仍可用。";
    return;
  }
  try {
    const permission = await Notification.requestPermission();
    notificationStatus.textContent = permission === "granted"
      ? "已允许浏览器提醒；请保持监督页开着。部分手机浏览器仅显示网页内提醒。"
      : "未开启系统提醒，网页内提醒仍可用。";
  } catch { notificationStatus.textContent = "此浏览器无法开启系统提醒，网页内提醒仍可用。"; }
});

$("global-pause-btn").addEventListener("click", async () => {
  if (jobWatch) stopJobWatch();
  await apiJson("/supervise/api/global", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action: globalPaused ? "resume" : "pause" }),
  });
  refreshAll();
});

$("switch-global-model").addEventListener("click", async () => {
  if (!modelSelect.value) return;
  await apiJson("/supervise/api/model", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ config_id: modelSelect.value }),
  });
  refreshAll();
});

$("switch-conv-model").addEventListener("click", async () => {
  if (!modelSelect.value || !selectedConvId) return alert("请先选定模型和对话");
  await apiJson("/supervise/api/model", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ config_id: modelSelect.value, conversation_id: selectedConvId }),
  });
  refreshAll();
});

$("job-watch-start").addEventListener("click", () => {
  if (jobWatch) return;
  if (mode !== "full" || app.hidden || globalPaused || !navigator.locks
      || !/^三省实习海投 \(\d+轮\)$/.test(newConvSelect.selectedOptions[0]?.textContent || "")
      || !/\/ cn:hy4flash-free(?: \[当前主\])?$/.test(modelSelect.selectedOptions[0]?.textContent || "")) {
    return jobWatchStatus("请在完整控制台选中「三省实习海投」和免费 HY；需浏览器支持安全互斥锁。");
  }
  jobWatch = { epoch: sessionEpoch, conversation: newConvSelect.value, model: modelSelect.value, count: 0 };
  jobWatchStatus("已开启。只在任务正常结束后接续，最多 6 轮。");
  refreshAll();
});
$("job-watch-stop").addEventListener("click", () => stopJobWatch());

$("create-task-form").addEventListener("submit", async e => {
  e.preventDefault();
  if (manualLaunchPending || jobWatch) {
    createMsg.hidden = false;
    createMsg.textContent = "已有提交或自动续跑活动；请先关闭自动续跑，核对运行状态后再手动启动。";
    return;
  }
  manualLaunchPending = true;
  const payload = {
    goal: $("new-goal").value.trim(),
    conversation_id: newConvSelect.value || null,
    model_config_id: modelSelect.value || null,
    task_type: $("new-task-type").value || null,
    request_id: makeId("req"),
  };
  let result;
  try {
    result = await apiJson("/supervise/api/tasks", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(payload),
    });
  } catch {
    createMsg.hidden = false;
    createMsg.textContent = "请求没有收到回执，请核对运行状态，不要盲目重复提交。";
    return;
  } finally { manualLaunchPending = false; }
  const { status, data } = result;
  createMsg.hidden = false;
  if (status === 201 || status === 200) {
    $("new-goal").value = "";
    selectedTaskId = data.task_id;
    selectedConvId = data.conversation_id;
    createMsg.textContent = `已启动任务 ${data.task_id}`;
    refreshAll();
  } else {
    createMsg.textContent = `启动失败: ${data.error?.message || status}`;
  }
});

$("btn-pause").addEventListener("click", async () => { if (jobWatch) stopJobWatch(); await sendTaskAction("pause"); refreshAll(); });
$("btn-resume").addEventListener("click", async () => { await sendTaskAction("resume"); refreshAll(); });
$("btn-stop").addEventListener("click", async () => { if (jobWatch) stopJobWatch(); await sendTaskAction("cancel"); refreshAll(); });
$("btn-restart").addEventListener("click", async () => {
  const { status, data } = await sendTaskAction("restart", {});
  if (status >= 400) alert(data.error?.message || "无法重启");
  else if (data.task_id) selectedTaskId = data.task_id;
  refreshAll();
});

answerForm.addEventListener("submit", async e => {
  e.preventDefault();
  await sendTaskAction("answer", { text: $("answer-input").value.trim() });
  $("answer-input").value = "";
  refreshAll();
});

$("guidance-form").addEventListener("submit", async e => {
  e.preventDefault();
  if (!pendingGuidanceId) pendingGuidanceId = makeId("g");
  const payload = {
    guidance_id: pendingGuidanceId,
    observed: $("g-observed").value.trim() || "监督端核查",
    why_pivot: $("g-why").value.trim() || "远程调整执行方向",
    next_step: $("g-next").value.trim(),
    proof: $("g-proof").value.trim() || "输出实际执行证据",
  };
  const { status, data } = await sendTaskAction("steer", payload);
  guidanceMsg.hidden = false;
  if (status === 200 || status === 202) {
    pendingGuidanceId = null;
    $("g-observed").value = "";
    $("g-why").value = "";
    $("g-next").value = "";
    $("g-proof").value = "";
    guidanceMsg.textContent = data.deduplicated ? "已幂等去重。" : "指导已接收，等待工作 AI 接入并执行。";
    refreshAll();
  } else {
    guidanceMsg.textContent = `发送失败: ${data.error?.message || status}`;
  }
});

$("plan-form").addEventListener("submit", async e => {
  e.preventDefault();
  const split = v => v.split(/\r?\n/).map(s => s.trim()).filter(Boolean);
  const { status, data } = await sendTaskAction("plan", {
    task_type: $("plan-type").value.trim(),
    switch_reason: $("plan-switch-reason").value.trim(),
    route: split($("plan-route").value),
    checkpoints: split($("plan-checkpoints").value),
    acceptance_criteria: split($("plan-criteria").value),
  });
  planMsg.hidden = false;
  planMsg.textContent = status === 200 ? "规划与策略已保存。" : `保存失败: ${data.error?.message || status}`;
  if (status === 200) refreshAll();
});

async function submitAcceptance(decision, autoFix) {
  const note = $("accept-note").value.trim();
  const { status, data } = await sendTaskAction("accept", {
    status: decision,
    note,
    fix_guidance: autoFix ? (note || "验收未通过，请补充完整证据并修复问题。") : null,
    auto_fix: autoFix,
  });
  acceptMsg.hidden = false;
  acceptMsg.textContent = status === 200
    ? `验收判定已记录: ${data.acceptance?.status}${data.fix_action ? " · " + data.fix_action : ""}`
    : `判定失败: ${data.error?.message || status}`;
  refreshAll();
}

$("btn-accept-pass").addEventListener("click", () => submitAcceptance("pass", false));
$("btn-accept-fail").addEventListener("click", () => submitAcceptance("fail", true));
$("btn-accept-unverified").addEventListener("click", () => submitAcceptance("unverified", false));

const WORKFLOW_ID = /^[A-Za-z0-9_-]{1,80}$/;
let workflowDraft = null;
let workflowAvailable = false;
let workflowBusy = false;

function resetWorkflowEditor(enabled) {
  workflowDraft = null;
  workflowAvailable = false;
  workflowBusy = false;
  $("workflow-panel").hidden = !enabled;
  $("workflow-panel").open = false;
  $("workflow-pick").replaceChildren(Object.assign(document.createElement("option"), { value: "", textContent: "请选择模板" }));
  $("workflow-form").hidden = true;
  $("workflow-revision").value = "";
  $("workflow-title").value = "";
  $("workflow-steps").value = "";
  $("workflow-status").textContent = "尚未读取模板。";
  updateWorkflowButtons();
}

function updateWorkflowButtons() {
  $("workflow-refresh").disabled = workflowBusy;
  $("workflow-new").disabled = workflowBusy || !workflowAvailable;
  $("workflow-pick").disabled = workflowBusy || !workflowAvailable;
  $("workflow-save").disabled = workflowBusy || !workflowAvailable || !workflowDraft;
}

function workflowForm(template) {
  workflowDraft = { id: template.id, revision: template.revision };
  $("workflow-form").hidden = false;
  $("workflow-title").value = template.title;
  $("workflow-revision").value = String(template.revision);
  $("workflow-steps").value = JSON.stringify(template.steps, null, 2);
  updateWorkflowButtons();
}

function workflowFailure(status) {
  if (status >= 200 && status < 300) return "未收到有效回执。请先重新读取模板核对结果。";
  if (status === 404 || status === 501) return "当前网关或手机端不支持该请求，或该模板不存在。未保存。";
  if (status === 401 || status === 403) return "需要有效的完整控制会话。未保存。";
  if (status === 409) return "保存冲突：版本已变或模板已满。先复制草稿，再重新读取模板。未覆盖现有版本。";
  if (status >= 500) return "手机端或网关暂不可用；请重新读取模板核对结果，不要直接重试。";
  return "请求未通过校验，检查标题、步骤及长度。未保存。";
}

async function workflowRequest(send, done) {
  if (workflowBusy || mode !== "full" || app.hidden) return;
  const epoch = sessionEpoch;
  workflowBusy = true;
  updateWorkflowButtons();
  try {
    const result = await send();
    if (epoch === sessionEpoch) done(result);
  } catch {
    if (epoch === sessionEpoch) $("workflow-status").textContent = "请求中断。请先重新读取模板核对结果。";
  } finally {
    if (epoch === sessionEpoch) {
      workflowBusy = false;
      updateWorkflowButtons();
    }
  }
}

$("workflow-refresh").addEventListener("click", () => workflowRequest(
  () => apiRead("/supervise/api/workflows"),
  ({ status, data }) => {
    workflowAvailable = status === 200 && Array.isArray(data?.templates);
    if (!workflowAvailable) {
      $("workflow-status").textContent = workflowFailure(status);
      return;
    }
    const options = [Object.assign(document.createElement("option"), { value: "", textContent: "请选择模板" })];
    for (const item of data.templates) {
      if (typeof item?.id !== "string" || !WORKFLOW_ID.test(item.id)) continue;
      options.push(Object.assign(document.createElement("option"), {
        value: item.id, textContent: String(item.title || item.id) + " · v" + item.revision,
      }));
    }
    $("workflow-pick").replaceChildren(...options);
    $("workflow-status").textContent = "已读取 " + (options.length - 1) + " 个模板。";
  },
));

$("workflow-pick").addEventListener("change", () => {
  const id = $("workflow-pick").value;
  if (!workflowAvailable || !WORKFLOW_ID.test(id)) return;
  return workflowRequest(() => apiRead("/supervise/api/workflow?id=" + encodeURIComponent(id)), ({ status, data }) => {
    if (status === 200 && data?.id === id && Number.isInteger(data.revision) && data.revision > 0 && Array.isArray(data.steps)) {
      workflowForm(data);
      $("workflow-status").textContent = "已读取版本 " + data.revision + "。";
    } else {
      $("workflow-status").textContent = workflowFailure(status);
    }
  });
});

$("workflow-new").addEventListener("click", () => {
  if (workflowBusy || !workflowAvailable || mode !== "full" || app.hidden) return;
  workflowForm({ id: makeId("workflow"), revision: 0, title: "", steps: [
    { id: "step-1", title: "", instruction: "" }, { id: "step-2", title: "", instruction: "" },
  ] });
  $("workflow-status").textContent = "新模板尚未保存。";
});

function workflowPayload(draft, title, text) {
  if (!draft || !WORKFLOW_ID.test(draft.id) || !Number.isInteger(draft.revision) ||
      draft.revision < 0 || draft.revision >= 2147483647 || typeof title !== "string" ||
      !title.trim() || title.length > 100 || text.length > 128 * 1024) return null;
  let steps;
  try { steps = JSON.parse(text); } catch { return null; }
  if (!Array.isArray(steps) || steps.length < 2 || steps.length > 8 ||
      !steps.every(s => s && typeof s === "object" && Object.keys(s).length === 3 &&
        typeof s.id === "string" && WORKFLOW_ID.test(s.id) &&
        typeof s.title === "string" && s.title.trim() && s.title.length <= 100 &&
        typeof s.instruction === "string" && s.instruction.trim() && s.instruction.length <= 2000) ||
      new Set(steps.map(s => s.id)).size !== steps.length) return null;
  return { id: draft.id, expected_revision: draft.revision, title, steps };
}

$("workflow-form").addEventListener("submit", event => {
  event.preventDefault();
  if (workflowBusy || !workflowAvailable || mode !== "full" || app.hidden) return;
  const body = workflowPayload(workflowDraft, $("workflow-title").value, $("workflow-steps").value);
  if (!body) {
    $("workflow-status").textContent = "步骤格式不正确。请填写 2–8 个编号唯一的步骤。";
    return;
  }
  return workflowRequest(() => {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), READ_TIMEOUT_MS);
    return apiJson("/supervise/api/workflow", {
      method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body), signal: controller.signal,
    }).finally(() => clearTimeout(timer));
  }, ({ status, data }) => {
    if (status === (body.expected_revision === 0 ? 201 : 200) && data?.id === body.id &&
        data.revision === body.expected_revision + 1 && typeof data.title === "string" && Array.isArray(data.steps)) {
      workflowForm(data);
      $("workflow-status").textContent = "手机端确认保存版本 " + data.revision + "。没有启动任何任务。";
    } else {
      $("workflow-status").textContent = workflowFailure(status);
    }
  });
});

checkSession();
