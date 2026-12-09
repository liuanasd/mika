const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");
const path = require("node:path");
const source = fs.readFileSync(path.join(__dirname, "../web/supervise.js"), "utf8");
const steps = [{id:"read",title:"Read",instruction:"Read the case"}, {id:"review",title:"Review",instruction:"Check the result"}];
function setup() {
  const elements = new Map();
  function dom(id) {
    if (!elements.has(id)) elements.set(id, {
      listeners: {}, addEventListener(name, fn) { this.listeners[name] = fn; },
      replaceChildren(...children) { this.children = children; },
    });
    return elements.get(id);
  }
  const reads = [], writes = [];
  const ctx = vm.createContext({ document:{title:"Mika",getElementById:dom,createElement:()=>({})},
    AbortController, setTimeout, clearTimeout, window:{crypto:{randomUUID:()=> "abcdef123456-7890"}},
    reads, writes, steps });
  vm.runInContext(source.replace(/\ncheckSession\(\);\s*$/, ""), ctx);
  const run = js => vm.runInContext(js, ctx);
  const event = (id, type) => dom(id).listeners[type]({preventDefault() {}});
  run(`apiRead=async p=>{ reads.push(p); return p.endsWith("workflows") ?
      {status:200,data:{templates:[{id:"study",title:"Study",revision:4}]}} :
      {status:200,data:{id:"study",title:"Study",revision:4,steps}}; };
    apiJson=async (p,o)=>{ const b=JSON.parse(o.body); writes.push([p,b]); return {
      status:b.expected_revision===0?201:200,data:{id:b.id,title:b.title,revision:b.expected_revision+1,steps:b.steps},
    }; }; resetWorkflowEditor(true);`);
  return {dom,run,reads,writes,event};
}

test("load and update a revision with confirmed receipt; only the template endpoint writes", async () => {
  const h=setup();
  await h.event("workflow-refresh","click");
  h.dom("workflow-pick").value="study";
  await h.event("workflow-pick","change");
  assert.equal(h.dom("workflow-revision").value,"4");
  h.dom("workflow-title").value="New plan";
  await h.event("workflow-form","submit");
  assert.equal(h.writes.length,1);
  assert.deepEqual(JSON.parse(JSON.stringify(h.writes[0])),["/supervise/api/workflow",
    {id:"study",expected_revision:4,title:"New plan",steps}]);
  assert.equal(h.dom("workflow-revision").value,"5");
  assert.match(h.dom("workflow-status").textContent,/5/);
});

test("old gateway, scoped session, and invalid step data never write", async () => {
  const h=setup();
  h.run('apiRead=async()=>({status:404,data:{}});');
  await h.event("workflow-refresh","click");
  assert.equal(h.dom("workflow-new").disabled,true);
  await h.event("workflow-form","submit");
  h.run('workflowAvailable=true; mode="scoped";');
  await h.event("workflow-form","submit");
  h.run('mode="full"; workflowForm({id:"study",revision:1,title:"Study",steps});');
  h.dom("workflow-steps").value=JSON.stringify([{...steps[0],command:"anything"},steps[1]]);
  await h.event("workflow-form","submit");
  assert.deepEqual(h.writes,[]);
});

test("conflict preserves draft and does not retry or fabricate a new revision", async () => {
  const h=setup();
  h.run(`workflowAvailable=true; workflowForm({id:"study",revision:4,title:"Study",steps});
    apiJson=async (p,o)=>{ writes.push([p,JSON.parse(o.body)]); return {status:409,data:{}}; };`);
  h.dom("workflow-title").value="Locally edited";
  await h.event("workflow-form","submit");
  assert.equal(h.writes.length,1);
  assert.equal(h.dom("workflow-revision").value,"4");
  assert.equal(h.dom("workflow-title").value,"Locally edited");
});
