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

let mode = "full";
let selectedTaskId = null;
let selectedConvId = null;
let lastSeq = 0;
let pollTimer = null;
let pendingGuidanceId = null;
let globalPaused = false;
let recentEvents = [];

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

function showLogin(message) {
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
  mode = sess.mode || "full";
  if (sess.task_id) selectedTaskId = sess.task_id;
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

function renderTaskDetail(t) {
  if (!t) return;
  detailTitle.textContent = t.goal || t.task_id;
  statusBadge.textContent = `${t.status || "-"} (step ${t.current_step ?? 0}, v${t.state_version ?? 0})`;
  const wake = t.wake || {};
  wakeBanner.textContent = wake.should_wake
    ? `需关注: ${wake.reason}${wake.detail ? " · " + wake.detail : ""}`
    : `正常推进 (${wake.mode || "pull_on_page"})`;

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
  recentEvents = recentEvents.concat(events).slice(-30);
  eventsBox.replaceChildren();
  recentEvents.slice().reverse().forEach(ev => {
    const card = el("div", "run-card");
    card.appendChild(el("div", "label", `#${ev.seq} ${ev.type} [${ev.severity}]${ev.repeat_count > 1 ? " ×" + ev.repeat_count : ""}`));
    card.appendChild(el("div", "run-progress", `${ev.task_id} (${ev.phase}): ${ev.summary}`));
    eventsBox.appendChild(card);
  });
}

async function refreshAll() {
  if (mode === "scoped") {
    const { status, data } = await apiJson("/supervise/api/task");
    if (status === 401) return showLogin("授权已撤销或会话失效，请重新登录。");
    if (status !== 200) {
      onlineDot.classList.add("off");
      wakeBanner.textContent = `暂不可达 (${data.error?.code || status})`;
      return;
    }
    onlineDot.classList.remove("off");
    renderTaskDetail(data);
    return;
  }

  const { status, data } = await apiJson(`/supervise/api/overview?since_seq=${lastSeq}`);
  if (status === 401) return showLogin("手机已关闭远程控制或撤销授权，会话已失效。");
  if (status !== 200) {
    onlineDot.classList.add("off");
    systemStatus.textContent = `手机离线或重连中 (${data.error?.code || status})，会话已保留，手机上线自动恢复`;
    return;
  }
  onlineDot.classList.remove("off");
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

  appendEvents(data.events);

  if (!selectedTaskId && running.length) {
    selectedTaskId = running[0].task_id;
    selectedConvId = running[0].conversation_id || running[0].task_id;
  } else if (!selectedTaskId && (data.conversations || []).length) {
    selectedConvId = data.conversations[0].conversation_id;
    selectedTaskId = selectedConvId;
  }

  if (selectedTaskId) {
    const detail = await apiJson(`/supervise/api/task?id=${encodeURIComponent(selectedTaskId)}&since_seq=0`);
    if (detail.status === 200) renderTaskDetail(detail.data);
  }
  if (selectedConvId) {
    const convRes = await apiJson(`/supervise/api/conversation?id=${encodeURIComponent(selectedConvId)}`);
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
  selectedTaskId = taskId;
  selectedConvId = convId || taskId;
  refreshAll();
}

async function sendTaskAction(action, payload) {
  if (!selectedTaskId) return alert("请先从左侧选择一个任务或对话");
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
    body: JSON.stringify({ task_id: selectedTaskId, action, payload: payload || {} }),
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
  await apiJson("/supervise/logout", { method: "POST" });
  showLogin();
});

$("refresh-now").addEventListener("click", refreshAll);

$("global-pause-btn").addEventListener("click", async () => {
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

$("create-task-form").addEventListener("submit", async e => {
  e.preventDefault();
  const payload = {
    goal: $("new-goal").value.trim(),
    conversation_id: newConvSelect.value || null,
    model_config_id: modelSelect.value || null,
    task_type: $("new-task-type").value || null,
    request_id: makeId("req"),
  };
  const { status, data } = await apiJson("/supervise/api/tasks", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(payload),
  });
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

$("btn-pause").addEventListener("click", async () => { await sendTaskAction("pause"); refreshAll(); });
$("btn-resume").addEventListener("click", async () => { await sendTaskAction("resume"); refreshAll(); });
$("btn-stop").addEventListener("click", async () => { await sendTaskAction("cancel"); refreshAll(); });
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

checkSession();
