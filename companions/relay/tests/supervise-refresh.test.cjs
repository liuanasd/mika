const assert = require('node:assert/strict');
const fs = require('node:fs');
const test = require('node:test');
const vm = require('node:vm');
const path = require('node:path');

const source = fs.readFileSync(path.join(__dirname, '../web/supervise.js'), 'utf8');

async function start() {
  const elements = new Map();
  const element = () => ({
    value: '', textContent: '', options: [], hidden: false,
    children: [], handlers: {}, classList: { add() {}, remove() {} },
    replaceChildren() { this.children = []; },
    appendChild(child) { this.children.push(child); },
    append(...children) { this.children.push(...children); },
    addEventListener(name, callback) { this.handlers[name] = callback; },
    setAttribute(name, value) { this[name] = value; },
    removeAttribute(name) { delete this[name]; },
  });
  const get = id => {
    if (!elements.has(id)) elements.set(id, element());
    return elements.get(id);
  };
  const requests = [];
  const timers = new Map();
  let nextTimer = 0;
  const tick = () => new Promise(resolve => setImmediate(resolve));
  const notifications = [];
  function Notification(title, options) { notifications.push({ title, ...options }); }
  Notification.permission = "granted";
  const context = vm.createContext({
    Notification,
    document: { getElementById: get, createElement: element },
    fetch: async (url, options) => {
      if (url === '/supervise/session') return { status: 200, json: async () => ({ connected: false }) };
      return new Promise((resolve, reject) => {
        options.signal?.addEventListener('abort', () => reject(new Error('aborted')), { once: true });
        requests.push({ url, options, reply: data => resolve({ status: 200, json: async () => data }) });
      });
    },
    window: { confirm: () => true },
    AbortController,
    setTimeout: callback => { timers.set(++nextTimer, callback); return nextTimer; },
    clearTimeout: id => { timers.delete(id); },
    setInterval: () => 1,
    clearInterval() {},
  });
  vm.runInContext(source, context);
  await tick();
  return { get, requests, timers, tick, notifications, run: script => vm.runInContext(script, context) };
}

test('coalesces polls instead of applying two overview responses out of order', async () => {
  const h = await start();
  h.run('showApp({mode:"full"}); refreshAll(); refreshAll()');
  assert.equal(h.requests.length, 1);
  h.requests[0].reply({ latest_event_seq: 7, events: [{ seq: 7, summary: 'unique' }] });
  await h.tick();
  assert.equal(h.requests.length, 2);
  assert.match(h.requests[1].url, /since_seq=7$/);
  h.requests[1].reply({ latest_event_seq: 7 });
  await h.tick();
  assert.equal(h.get('events-box').children.length, 1);
});

test('ignores a task detail received after switching to a different task', async () => {
  const h = await start();
  h.run('showApp({mode:"full"}); selectTarget("old", "old")');
  h.requests[0].reply({});
  await h.tick();
  assert.match(h.requests[1].url, /id=old/);
  h.run('selectTarget("new", "new")');
  h.requests[1].reply({ task_id: 'old', goal: 'old task', status: 'running' });
  await h.tick();
  assert.notEqual(h.get('detail-title').textContent, 'old task');
  h.requests[2].reply({});
  await h.tick();
  h.requests[3].reply({ task_id: 'new', goal: 'new task', status: 'failed' });
  await h.tick();
  h.requests[4].reply({ turns: [] });
  await h.tick();
  assert.equal(h.get('detail-title').textContent, 'new task');
  assert.match(h.get('status-badge').textContent, /^failed/);
});

test('does not apply a response from the previous authorization session', async () => {
  const h = await start();
  h.run('showApp({mode:"full"}); showLogin(); showApp({mode:"scoped",task_id:"new"})');
  h.requests[0].reply({ latest_event_seq: 9, events: [{ seq: 9, summary: 'old session' }] });
  await h.tick();
  assert.equal(h.get('events-box').children.length, 0);
  assert.equal(h.requests[1].url, '/supervise/api/task');
  h.requests[1].reply({ task_id: 'new', status: 'running' });
  await h.tick();
  assert.equal(h.get('detail-title').textContent, 'new');
});

test('a hung status read times out and the next refresh can recover', async () => {
  const h = await start();
  h.run('showApp({mode:"full"})');
  assert.equal(h.timers.size, 1);
  h.timers.values().next().value();
  await h.tick();
  assert.match(h.get('system-status').textContent, /刷新失败/);
  h.run('refreshAll()');
  assert.equal(h.requests.length, 2);
  h.requests[1].reply({ server_version: 'test' });
  await h.tick();
  assert.match(h.get('system-status').textContent, /手机在线/);
  assert.equal(h.timers.size, 0);
});

test('failed and awaiting-review tasks never show a running hint', async () => {
  const h = await start();
  h.run('renderTaskDetail({status:"failed"})');
  assert.match(h.get('wake-banner').textContent, /任务失败，已停止/);
  h.run('renderTaskDetail({status:"verifying"})');
  assert.equal(h.get('wake-banner').textContent, '等待验收');
});

test('locked phone is reported as waiting for its owner, not as running', async () => {
  const h = await start();
  h.run('renderTaskDetail({task_id:"lock-test",status:"waiting_on_phone",current_step:3,state_version:4,wake:{reason:"stuck",detail:"waiting_unlock"}})');
  assert.equal(h.get('wake-banner').textContent, '等待手机解锁');
});

test('replayed failed task event does not redisplay a dismissed alert or emit a second notification', async () => {
  const h = await start();
  h.run('firstOverview = false; appendEvents([{seq:42,type:"TEST_FAILED",task_id:"synthetic-local",summary:"controlled fixture"}])');
  assert.equal(h.get('supervisor-alert').hidden, false);
  assert.equal(h.get('supervisor-alert-detail').textContent, 'controlled fixture');
  assert.equal(h.notifications.length, 1);
  assert.ok(!JSON.stringify(h.notifications).includes('controlled fixture'));
  h.run('dismissAlert(); appendEvents([{seq:42,type:"TEST_FAILED",task_id:"synthetic-local",summary:"controlled fixture"}])');
  assert.equal(h.notifications.length, 1);
  assert.equal(h.get('supervisor-alert').hidden, true);
});

test('terminal failure acknowledgement survives state updates but does not mute a new failed task', async () => {
  const h = await start();
  h.run('renderTaskDetail({task_id:"same",status:"failed",state_version:7})');
  assert.equal(h.get('supervisor-alert').hidden, false);
  h.run('dismissAlert(); renderTaskDetail({task_id:"same",status:"failed",state_version:8})');
  assert.equal(h.get('supervisor-alert').hidden, true);
  assert.equal(h.notifications.length, 1);
  h.run('renderTaskDetail({task_id:"different",status:"failed",state_version:8})');
  assert.equal(h.get('supervisor-alert').hidden, false);
  assert.equal(h.notifications.length, 2);
});

function approvalFixture(h, id) {
  h.run(`mode = "full"; selectedTaskId = "task-1"; renderApproval({task_id:"task-1", pending_approval:{
    pending_id:"${id}", run_id:"run-1", action_digest:"test-digest",
    reason:"DESTRUCTIVE", expires_at_ms:Date.now() + 60000, can_preview:true, approve_original:true
  }})`);
  const card = h.get("pending-approval");
  const buttons = card.children[3].children;
  return { preview: buttons[0], approve: buttons[1], cancel: buttons[2], image: card.children[5] };
}

test("phase-two approval only sends a trusted explicit decision bound to one task, run, and action", async () => {
  const h = await start();
  const a = approvalFixture(h, "pending-1");
  await a.approve.handlers.click({ isTrusted: false });
  assert.equal(h.requests.length, 0);
  const decision = a.approve.handlers.click({ isTrusted: true });
  const post = JSON.parse(h.requests[0].options.body);
  assert.deepEqual(post, {
    task_id: "task-1", action: "approval-decision",
    payload: { pending_id: "pending-1", run_id: "run-1", action_digest: "test-digest", decision: "continue" }
  });
  await a.cancel.handlers.click({ isTrusted: true });
  assert.equal(h.requests.length, 1);
  h.requests[0].reply({ ok: true });
  await decision;
});

test("late redacted preview is discarded after selecting a new pending action", async () => {
  const h = await start();
  const a = approvalFixture(h, "pending-1");
  const imageLoad = a.preview.handlers.click({ isTrusted: true });
  assert.equal(JSON.parse(h.requests[0].options.body).action, "approval-preview");
  const next = approvalFixture(h, "pending-2");
  h.requests[0].reply({ mime: "image/png", image_base64: "AAAA" });
  await imageLoad;
  assert.equal(a.image.src, undefined);
  assert.equal(next.image.src, undefined);
  assert.equal(next.image.hidden, true);
});
