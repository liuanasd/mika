const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");
const path = require("node:path");
const source = fs.readFileSync(path.join(__dirname, "../web/supervise.js"), "utf8");

function harness(detail, submit = {status:201,data:{conversation_id:"c",task_id:"c"}}) {
  const e = new Map();
  const dom = id => {
    if (!e.has(id)) e.set(id, {addEventListener() {}, textContent:""});
    return e.get(id);
  };
  const writes = [];
  const disk = new Map();
  const c = vm.createContext({
    document:{title:"Mika",getElementById:dom}, AbortController, setTimeout, clearTimeout,
    navigator:{locks:{request:async (_key,_options,cb)=>cb({})}},
    localStorage:{getItem:k=>disk.get(k)??null,setItem:(k,v)=>disk.set(k,v)},
    detail, submit, writes,
    overview:{global_paused:false,running:[],models:[{config_id:"hy",model:"cn:hy4flash-free"}],
      conversations:[{conversation_id:"c",title:"三省实习海投"}]},
  });
  vm.runInContext(source.replace(/\ncheckSession\(\);\s*$/, ""),c);
  const run = code => vm.runInContext(code,c);
  run(`apiRead = async () => ({status:200,data:detail});
       apiJson = async (_url,o) => { writes.push(JSON.parse(o.body)); return submit; };
       jobWatch={epoch:0,conversation:"c",model:"hy",count:0};`);
  return {tick:()=>run("tickJobWatch(overview,0)"),writes,run,disk,dom};
}
const good = {task_id:"c",status:"done",state_version:5,needs_phone_approval:false,retry_halted:false,blockers:[],wake:{reason:"ready_to_finish"}};

test("normal completion is submitted once even when repeatedly polled", async () => {
  const h=harness(good);
  await h.tick(); await h.tick();
  assert.equal(h.writes.length,1);
  assert.match(h.writes[0].goal,/不点「立即沟通」/);
  assert.equal(h.writes[0].request_id,"jobwatch-c-5");
});
for (const [label,delta] of Object.entries({
  paused:{status:"paused"}, manualStop:{status:"cancelled"}, failed:{status:"failed"},
  verifying:{status:"verifying"}, approval:{needs_phone_approval:true},
  retryHalted:{retry_halted:true}, limit:{current_activity:"平台提示限流"},
  malformed:{state_version:null}, blocker:{blockers:["待核对"]},
})) test(label+" cannot start another task", async () => {
  const h=harness({...good,...delta}); await h.tick();
  assert.equal(h.writes.length,0); assert.ok(h.run("jobWatch === null"));
});
test("does not start while a task is running or when globally paused", async () => {
  const h=harness(good);
  h.run("overview.running=[{task_id:'other'}]"); await h.tick();
  assert.equal(h.writes.length,0);
  h.run("overview.running=[]; overview.global_paused=true"); await h.tick();
  assert.equal(h.writes.length,0); assert.ok(h.run("jobWatch === null"));
});
test("a failed request is not retried even after rearming", async () => {
  const h=harness(good,{status:502,data:{}});
  await h.tick();
  h.run('jobWatch={epoch:0,conversation:"c",model:"hy",count:0}');
  await h.tick(); assert.equal(h.writes.length,1);
});
