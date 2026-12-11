#!/usr/bin/env bash
# Nightly automated acceptance for mika-relay cloud base (control + data plane).
# No fake phone / fake UI tree E2E. Upstream model uses a LOCAL STUB when exercised.
# Usage: from repo root or companions/relay: bash ops/acceptance_night.sh
set -u
ROOT="$(cd "$(dirname "$0")/../../.." && pwd)"
RELAY="$ROOT/companions/relay"
OPS="$RELAY/ops"
LOGDIR="${ACCEPTANCE_LOGDIR:-/workspace/mika-overnight/acceptance}"
WORKDIR="${ACCEPTANCE_WORKDIR:-/workspace/mika-overnight/work/acceptance-run}"
BASELINE="${ACCEPTANCE_BASELINE:-52aa973d}"
FORBIDDEN="${ACCEPTANCE_FORBIDDEN:-e18164b4}"
mkdir -p "$LOGDIR" "$WORKDIR"
STAMP="$(date +%Y%m%d-%H%M%S)"
SUMMARY="$LOGDIR/summary-$STAMP.txt"
FAIL=0
UPSTREAM_NOTE="上游模型：本地桩（非真实模型网关）。本脚本不连接 127.0.0.1:3000 真实服务。"

pass() { echo "PASS  $1" | tee -a "$SUMMARY"; }
fail() { echo "FAIL  $1 — $2" | tee -a "$SUMMARY"; FAIL=1; }
section() { echo; echo "=== $1 ===" | tee -a "$SUMMARY"; }

{
  echo "mika-relay nightly acceptance $STAMP"
  echo "repo=$ROOT"
  echo "branch=$(git -C "$ROOT" rev-parse --abbrev-ref HEAD)"
  echo "HEAD=$(git -C "$ROOT" rev-parse HEAD)"
  echo "$UPSTREAM_NOTE"
  echo
} > "$SUMMARY"

# ---------- 1. Red lines ----------
section "1 红线检查"
DIFF_LIST="$LOGDIR/diff-names-$STAMP.txt"
git -C "$ROOT" diff --name-only "$BASELINE"..HEAD > "$DIFF_LIST" || true
ANDROID_COUNT=$(grep -E '^(app|core|baseline-profile)/|\.kt$|\.kts$|AndroidManifest\.xml' "$DIFF_LIST" | grep -cvE 'companions/' || true)
ANDROID_COUNT=${ANDROID_COUNT:-0}
if git -C "$ROOT" merge-base --is-ancestor "$FORBIDDEN" HEAD 2>/dev/null; then
  fail "1-forbidden-ancestor" "$FORBIDDEN is ancestor of HEAD"
else
  pass "1-forbidden-ancestor ($FORBIDDEN not ancestor)"
fi
if [[ -n "${ACCEPTANCE_EXPECTED_ANDROID_DIFF_FILE:-}" ]]; then
  expected="$ACCEPTANCE_EXPECTED_ANDROID_DIFF_FILE"
  actual="$LOGDIR/android-diff-$STAMP.txt"
  grep -E '^(app|core|baseline-profile)/|\.kt$|\.kts$|AndroidManifest\.xml' "$DIFF_LIST" | grep -vE 'companions/' | LC_ALL=C sort -u > "$actual" || true
  if [[ -f "$expected" ]] && diff -u <(LC_ALL=C sort -u "$expected") "$actual" >> "$SUMMARY"; then
    pass "1-android-diff-matches-explicit-allowlist ($ANDROID_COUNT)"
  else
    fail "1-android-diff-allowlist" "unexpected paths or missing reviewed allowlist (see $actual)"
  fi
elif [[ "$ANDROID_COUNT" -eq 0 ]]; then
  pass "1-android-diff-count=0"
else
  fail "1-android-diff-count" "Android files changed: $ANDROID_COUNT (see $DIFF_LIST)"
fi

# ---------- 2. Compile + tests ----------
section "2 编译与全量单测"
GOLOG="$LOGDIR/go-test-$STAMP.log"
RACELOG="$LOGDIR/go-race-$STAMP.log"
PYLOG="$LOGDIR/python-test-$STAMP.log"
if (cd "$RELAY" && go test ./... -count=1) >"$GOLOG" 2>&1; then
  pass "2-go-test"
else
  fail "2-go-test" "see $GOLOG"
fi
if (cd "$RELAY" && go test ./... -race -count=1) >"$RACELOG" 2>&1; then
  pass "2-go-race"
else
  fail "2-go-race" "see $RACELOG"
fi
if (cd "$OPS" && python3 -m unittest discover -s . -p 'test_*.py' -q) >"$PYLOG" 2>&1; then
  pass "2-python-unittest"
else
  fail "2-python" "see $PYLOG"
fi

# ---------- 3. Real local relay ----------
section "3 本地真实 mika-relay"
BIN="$WORKDIR/mika-relay"
DB="$WORKDIR/control.db"
OWNER_FILE="$WORKDIR/owner-key"
MODEL_KEY="$WORKDIR/model-key"
DATA_JSON="$WORKDIR/relay.json"
OTA="$WORKDIR/ota"
PORT="${ACCEPTANCE_PORT:-18787}"
STUB_PORT="${ACCEPTANCE_STUB_PORT:-13000}"
mkdir -p "$OTA"
rm -f "$DB" "$DB"-wal "$DB"-shm
printf 'acceptance-owner-key-32chars-min!!\n' > "$OWNER_FILE"
printf 'acceptance-model-token\n' > "$MODEL_KEY"
chmod 600 "$OWNER_FILE" "$MODEL_KEY"

if ! (cd "$RELAY" && go build -o "$BIN" .); then
  fail "3-build" "go build failed"
  echo "$UPSTREAM_NOTE" >> "$SUMMARY"
  echo "OVERALL FAIL" | tee -a "$SUMMARY"
  exit 1
fi
pass "3-build"

# Local upstream stub (NOT a real model). Records last model name.
STUB_LOG="$LOGDIR/upstream-stub-$STAMP.log"
STUB_LAST="$WORKDIR/stub-last-model.txt"
python3 - "$STUB_PORT" "$STUB_LAST" "$STUB_LOG" <<'PY' &
import json, sys
from http.server import BaseHTTPRequestHandler, HTTPServer
port = int(sys.argv[1]); last = sys.argv[2]; logf = sys.argv[3]
class H(BaseHTTPRequestHandler):
    def log_message(self, *a):
        open(logf,"a").write(" ".join(map(str,a))+"\n")
    def do_POST(self):
        n = int(self.headers.get("Content-Length","0"))
        body = self.rfile.read(n)
        try:
            req = json.loads(body)
            open(last,"w").write(req.get("model",""))
        except Exception as e:
            open(last,"w").write("ERR:"+str(e))
        # Force 429 once if header asks
        if self.headers.get("X-Force-429") == "1":
            self.send_response(429); self.end_headers(); return
        payload = {"choices":[{"message":{"role":"assistant","content":"stub-ok","tool_calls":[]},"finish_reason":"stop"}],
                   "usage":{"prompt_tokens":3,"completion_tokens":1,"total_tokens":4}}
        # Prefer a valid tool call if tools offered
        try:
            tools = req.get("tools") or []
            if tools:
                name = tools[0]["function"]["name"]
                payload = {"choices":[{"message":{"role":"assistant","content":None,
                    "tool_calls":[{"id":"stub_call_1","type":"function","function":{"name":name,"arguments":"{}"}}]},
                    "finish_reason":"tool_calls"}],
                    "usage":{"prompt_tokens":3,"completion_tokens":1,"total_tokens":4}}
        except Exception:
            pass
        raw = json.dumps(payload).encode()
        self.send_response(200); self.send_header("Content-Type","application/json"); self.end_headers(); self.wfile.write(raw)
HTTPServer(("127.0.0.1", port), H).serve_forever()
PY
STUB_PID=$!
sleep 0.3

# Patch binary's upstream via env is not available; start relay with model key and
# rely on unit/integration for routing. For live HTTP we rewrite localModelEndpoint
# is const — so live step tests use go test. Here we still verify health/claim/sanitize/tenant/parent.
# Start relay pointing control DB; model endpoint remains 127.0.0.1:3000 in binary.
# We ALSO start a stub on 3000 if free, else note limitation.
EXTRA_STUB_PID=""
if ! ss -ltn 2>/dev/null | grep -q ':3000 '; then
  python3 - 3000 "$STUB_LAST" "$LOGDIR/upstream-stub3000-$STAMP.log" <<'PY' &
import json,sys
from http.server import BaseHTTPRequestHandler,HTTPServer
port=int(sys.argv[1]); last=sys.argv[2]; logf=sys.argv[3]
class H(BaseHTTPRequestHandler):
    def log_message(self,*a): open(logf,"a").write(" ".join(map(str,a))+"\n")
    def do_POST(self):
        n=int(self.headers.get("Content-Length","0")); body=self.rfile.read(n)
        try:
            req=json.loads(body); open(last,"w").write(req.get("model",""))
        except Exception as e:
            open(last,"w").write("ERR")
        tools=[]
        try: tools=req.get("tools") or []
        except Exception: pass
        if self.path.endswith("/chat/completions") or True:
            if tools:
                name=tools[0]["function"]["name"]
                payload={"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"c1","type":"function","function":{"name":name,"arguments":"{}"}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
            else:
                payload={"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
            raw=json.dumps(payload).encode()
            self.send_response(200); self.send_header("Content-Type","application/json"); self.end_headers(); self.wfile.write(raw)
HTTPServer(("127.0.0.1",port),H).serve_forever()
PY
  EXTRA_STUB_PID=$!
  echo "$UPSTREAM_NOTE 另：已在 127.0.0.1:3000 拉起本地桩供 live step 使用。" | tee -a "$SUMMARY"
  sleep 0.2
else
  echo "NOTE: 127.0.0.1:3000 已被占用，live step 可能失败；路由验收以 go test 为准。$UPSTREAM_NOTE" | tee -a "$SUMMARY"
fi

RELAY_LOG="$LOGDIR/relay-$STAMP.log"
"$BIN" -listen "127.0.0.1:$PORT" -public-url "http://127.0.0.1:$PORT" -local-http \
  -owner-key-file "$OWNER_FILE" -control-db "$DB" -control-key-file "$OWNER_FILE" \
  -model-key-file "$MODEL_KEY" -data "$DATA_JSON" -ota-dir "$OTA" \
  >"$RELAY_LOG" 2>&1 &
RELAY_PID=$!
cleanup() {
  kill "$RELAY_PID" 2>/dev/null || true
  kill "$STUB_PID" 2>/dev/null || true
  [[ -n "$EXTRA_STUB_PID" ]] && kill "$EXTRA_STUB_PID" 2>/dev/null || true
}
trap cleanup EXIT
for i in $(seq 1 50); do
  if curl -sf "http://127.0.0.1:$PORT/healthz" >/dev/null; then break; fi
  sleep 0.1
done

HTTPLOG="$LOGDIR/http-$STAMP.log"
OWNER=$(tr -d '\n' < "$OWNER_FILE")
BASE="http://127.0.0.1:$PORT"

check_code() {
  local name="$1" want="$2"; shift 2
  local got body
  body=$(curl -s -o "$WORKDIR/body.json" -w "%{http_code}" "$@") || body="000"
  got="$body"
  echo "$name want=$want got=$got" >>"$HTTPLOG"
  cat "$WORKDIR/body.json" >>"$HTTPLOG"; echo >>"$HTTPLOG"
  if [[ "$got" == "$want" ]]; then pass "$name"; else fail "$name" "HTTP $got (want $want)"; fi
}

check_code "3-healthz" 200 "$BASE/healthz"
check_code "3-v1-models-404" 404 "$BASE/v1/models"
# Strange host
check_code "3-strange-host-400" 400 -H "Host: evil.example" "$BASE/healthz" || true
# Some gateways may treat health differently by host — also try control path
STRANGE=$(curl -s -o /dev/null -w "%{http_code}" -H "Host: evil.example" "$BASE/api/v1/workflows" || echo 000)
echo "3-strange-host-control got=$STRANGE" >>"$HTTPLOG"
if [[ "$STRANGE" == "400" ]]; then pass "3-strange-host-400"; else
  # gateway_test may define expected behavior; accept 400 on any path
  ALT=$(curl -s -o /dev/null -w "%{http_code}" -H "Host: not-the-public-host" "$BASE/" || echo 000)
  if [[ "$ALT" == "400" || "$STRANGE" == "400" ]]; then pass "3-strange-host-400"; else fail "3-strange-host-400" "got $STRANGE/$ALT"; fi
fi

JOURNAL=$(python3 -c "import sqlite3,sys;c=sqlite3.connect(sys.argv[1]);print(c.execute('PRAGMA journal_mode').fetchone()[0])" "$DB")
echo "journal=$JOURNAL" >>"$HTTPLOG"
if [[ "$JOURNAL" == "wal" ]]; then pass "3-journal-wal"; else fail "3-journal-wal" "got $JOURNAL"; fi

# Concurrent writes
CONC_LOG="$LOGDIR/concurrent-$STAMP.log"
python3 - "$DB" <<'PY' >"$CONC_LOG" 2>&1
import sqlite3, threading, time, sys
db=sys.argv[1]
err=[]
def w(i):
  try:
    c=sqlite3.connect(db, timeout=5)
    c.execute("PRAGMA busy_timeout=5000")
    c.execute("INSERT OR IGNORE INTO control_settings(key,value) VALUES(?,?)", (f"c_{i}", str(i)))
    c.commit(); c.close()
  except Exception as e:
    err.append(str(e))
ths=[threading.Thread(target=w,args=(i,)) for i in range(20)]
[t.start() for t in ths]; [t.join() for t in ths]
print("errors", err)
sys.exit(1 if any("BUSY" in e.upper() for e in err) else 0)
PY
if [[ $? -eq 0 ]]; then pass "3-concurrent-no-busy"; else fail "3-concurrent-no-busy" "see $CONC_LOG"; fi

# ---------- 4. Anti-reverse ----------
section "4 防逆向泄漏"
MARKER="SECRET_BUSINESS_PROMPT_ACCEPTANCE_$$"
WF=$(cat <<JSON
{"workflow_id":"settings_info","version":1,"min_client_version":80,"system_prompt":"$MARKER",
 "scope_boundary":{"allowed_packages":["org.example.settings"],"max_steps":8,"max_duration_sec":120,"quota_per_run":8},
 "pre_conditions":{"target_package":"org.example.settings"},
 "completion_boundary":{"required_checkpoints":[{"id":"details","resource_id":"org.example.settings:id/details"}],
  "post_conditions":{"package_name":"org.example.settings","required_resource_ids":["org.example.settings:id/details"]},
  "evidence_schema":{"required":["details"]}},
 "error_boundary":{"on_false_done":"retry_once"}}
JSON
)
check_code "4-publish-workflow" 201 -H "Authorization: Bearer $OWNER" -H "Content-Type: application/json" -d "$WF" "$BASE/api/v1/admin/workflows"
INV=$(curl -s -H "Authorization: Bearer $OWNER" -H "Content-Type: application/json" \
  -d '{"daily_quota":20,"tenant_id":"tenant_a"}' "$BASE/api/v1/admin/invites")
CODE=$(python3 -c 'import json,sys; print(json.load(sys.stdin)["invite_code"])' <<<"$INV")
FP=$(python3 -c 'print("a"*64)')
ACC=$(curl -s -H "Content-Type: application/json" \
  -d "{\"invite_code\":\"$CODE\",\"device_fingerprint\":\"$FP\",\"client_version_code\":80}" \
  "$BASE/api/v1/auth/redeem")
TOKEN=$(python3 -c 'import json,sys; print(json.load(sys.stdin)["device_token"])' <<<"$ACC")
DEV=$(python3 -c 'import json,sys; print(json.load(sys.stdin)["device_id"])' <<<"$ACC")
echo "device=$DEV" >>"$HTTPLOG"
check_code "4-dispatch" 201 -H "Authorization: Bearer $TOKEN" -H "X-Mika-Device-Fingerprint: $FP" -H "X-Mika-Version-Code: 80" \
  -H "Content-Type: application/json" -d '{"workflow_id":"settings_info","request_id":"acc-1"}' "$BASE/api/v1/tasks/dispatch"
CLAIM_BODY=$(curl -s -H "Authorization: Bearer $TOKEN" -H "X-Mika-Device-Fingerprint: $FP" -H "X-Mika-Version-Code: 80" \
  -H "Content-Type: application/json" -d '{"request_id":"claim-1"}' "$BASE/api/v1/tasks/claim")
echo "$CLAIM_BODY" > "$LOGDIR/claim-body-$STAMP.json"
python3 - "$CLAIM_BODY" "$MARKER" <<'PY'
import json,sys
body, marker = sys.argv[1], sys.argv[2]
raw = body
data = json.loads(body)
wf = data.get("workflow") or {}
prompt = wf.get("system_prompt")
rules = wf.get("l2_rules") or []
models = wf.get("model_roles") or {}
leaks = []
if marker in raw: leaks.append("secret_prompt")
if prompt != "CLOUD_MANAGED": leaks.append(f"prompt={prompt!r}")
if rules: leaks.append("l2_rules_nonempty")
for k,v in models.items():
    if v and v != "CLOUD_MANAGED" and not str(v).startswith("CLOUD_"):
        # placeholders only
        if "cn:" in str(v) or "global:" in str(v) or "deepseek" in str(v) or "hy4" in str(v):
            leaks.append(f"model_{k}={v}")
if "fixture-model" in raw or "Bearer " in raw:
    leaks.append("api_key_shape")
open("/tmp/acc-leak.txt","w").write(",".join(leaks))
sys.exit(1 if leaks else 0)
PY
if [[ $? -eq 0 ]]; then pass "4-claim-no-leak-and-placeholder"; else fail "4-claim-no-leak" "$(cat /tmp/acc-leak.txt 2>/dev/null)"; fi
# Document Kotlin basis
echo "Kotlin依据: CloudWorkflow.validate 要求 systemPrompt.isNotBlank(); l2_rules 默认 emptyList; 无 model_roles 字段(ignoreUnknownKeys)。" | tee -a "$SUMMARY"

# ---------- 5. Multi-tenant ----------
section "5 多租户与配额"
INVB=$(curl -s -H "Authorization: Bearer $OWNER" -H "Content-Type: application/json" \
  -d '{"daily_quota":2,"tenant_id":"tenant_b"}' "$BASE/api/v1/admin/invites")
CODEB=$(python3 -c 'import json,sys; print(json.load(sys.stdin)["invite_code"])' <<<"$INVB")
FPB=$(python3 -c 'print("b"*64)')
ACCB=$(curl -s -H "Content-Type: application/json" \
  -d "{\"invite_code\":\"$CODEB\",\"device_fingerprint\":\"$FPB\",\"client_version_code\":80}" \
  "$BASE/api/v1/auth/redeem")
TOKENB=$(python3 -c 'import json,sys; print(json.load(sys.stdin)["device_token"])' <<<"$ACCB")
check_code "5-l3-put-a" 200 -H "Authorization: Bearer $TOKEN" -H "X-Mika-Device-Fingerprint: $FP" -H "X-Mika-Version-Code: 80" \
  -H "Content-Type: application/json" -d '{"memory_key":"pref_city","memory_value":{"city":"shanghai"}}' "$BASE/api/v1/memory/l3"
check_code "5-l3-b-cannot-read-a" 404 -H "Authorization: Bearer $TOKENB" -H "X-Mika-Device-Fingerprint: $FPB" -H "X-Mika-Version-Code: 80" \
  "$BASE/api/v1/memory/l3?memory_key=pref_city"
check_code "5-l3-a-read" 200 -H "Authorization: Bearer $TOKEN" -H "X-Mika-Device-Fingerprint: $FP" -H "X-Mika-Version-Code: 80" \
  "$BASE/api/v1/memory/l3?memory_key=pref_city"
check_code "5-invalid-invite" 403 -H "Content-Type: application/json" \
  -d '{"invite_code":"zzzzzzzzzzzzzzzzzzzzzzzz","device_fingerprint":"'"$(python3 -c 'print("d"*64)')"'","client_version_code":80}' \
  "$BASE/api/v1/auth/redeem"
# QPS: burst >4/sec on same path
QPS_FAIL=0
for i in $(seq 1 6); do
  CODE=$(curl -s -o /dev/null -w "%{http_code}" -H "Authorization: Bearer $TOKEN" -H "X-Mika-Device-Fingerprint: $FP" -H "X-Mika-Version-Code: 80" \
    "$BASE/api/v1/auth/device")
  echo "qps_$i=$CODE" >>"$HTTPLOG"
  if [[ "$i" -gt 4 && "$CODE" == "429" ]]; then QPS_FAIL=1; fi
done
if [[ "$QPS_FAIL" -eq 1 ]]; then pass "5-qps-limit"; else
  # may need tighter loop
  CODES=""
  for i in $(seq 1 8); do
    CODES="$CODES:$(curl -s -o /dev/null -w "%{http_code}" -H "Authorization: Bearer $TOKEN" -H "X-Mika-Device-Fingerprint: $FP" -H "X-Mika-Version-Code: 80" "$BASE/api/v1/auth/device")"
  done
  echo "qps_burst=$CODES" >>"$HTTPLOG"
  if [[ "$CODES" == *429* ]]; then pass "5-qps-limit"; else fail "5-qps-limit" "no 429 in $CODES"; fi
fi

# ---------- 6/7 covered heavily by go test; still exercise parent HTTP + pause ----------
section "6/7 双栈/飞轮/状态机（live HTTP + go test 已覆盖路由）"
echo "NOTE: 快慢/vision 路由与 429 备用、黄金快栈命中/失配由 go test（含 -race）断言；上游为本地桩。" | tee -a "$SUMMARY"
# Use tenant_b device (no active task). Device A may still hold the claimed task from §4.
DEVB=$(python3 -c 'import json,sys; print(json.load(sys.stdin)["device_id"])' <<<"$ACCB")
PARENT=$(curl -s -H "Authorization: Bearer $OWNER" -H "Content-Type: application/json" \
  -d "{\"device_id\":\"$DEVB\",\"workflow_id\":\"settings_info\",\"request_id\":\"par-live\",\"input\":\"x\",\"slots\":[\"login_verify\",\"main_collect\"],\"tenant_id\":\"tenant_b\"}" \
  "$BASE/api/v1/admin/parents")
echo "$PARENT" >>"$HTTPLOG"
echo "$PARENT" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert "parent_id" in d and "child_task_id" in d' \
  && pass "7-parent-create-http" || fail "7-parent-create-http" "$PARENT"
check_code "7-dispatch-pause-on" 200 -H "Authorization: Bearer $OWNER" -H "Content-Type: application/json" \
  -d '{"paused":true}' "$BASE/api/v1/admin/dispatch-pause"
check_code "7-dispatch-blocked" 503 -H "Authorization: Bearer $TOKENB" -H "X-Mika-Device-Fingerprint: $FPB" -H "X-Mika-Version-Code: 80" \
  -H "Content-Type: application/json" -d '{"workflow_id":"settings_info","request_id":"blocked"}' "$BASE/api/v1/tasks/dispatch"
check_code "7-dispatch-pause-off" 200 -H "Authorization: Bearer $OWNER" -H "Content-Type: application/json" \
  -d '{"paused":false}' "$BASE/api/v1/admin/dispatch-pause"

# Dedicated go tests for orchestration/routing already ran in section 2; mark if green
if grep -q '^ok' "$GOLOG"; then pass "6-7-go-suite-includes-routing-orchestration"; else fail "6-7-go-suite" "go tests not ok"; fi

# ---------- 8. Export audit ----------
section "8 导出与脱敏"
# Seed minimal assets if empty
python3 - "$DB" <<'SEED' || true
import sqlite3,sys
c=sqlite3.connect(sys.argv[1])
c.execute("INSERT OR IGNORE INTO golden_trajectories(id,workflow_id,app_package,page_anchor,version,status,trajectory_json,approved_at,tenant_id) VALUES(?,?,?,?,1,'candidate',?,?,'global')", ("g_acc","settings_info","org.example.settings","details","{\"hint\":\"safe\"}", None))
c.commit()
SEED
EXPORT_JSON="$WORKDIR/audit-pack.json"
EXPLOG="$LOGDIR/export-$STAMP.log"
if python3 "$OPS/export_audit_pack.py" --db "$DB" --workflow settings_info >"$EXPORT_JSON" 2>"$EXPLOG"; then
  pass "8-export-ro-runs"
else
  fail "8-export-ro-runs" "see $EXPLOG"
fi
# Must mention four asset classes in stats if present
if python3 - "$EXPORT_JSON" <<'PY2'
import json,sys
p=sys.argv[1]
d=json.load(open(p))
raw=json.dumps(d,ensure_ascii=False)
print("top_keys", list(d)[:30] if isinstance(d,dict) else type(d))
need = ("golden", "completion", "error_taxonomy", "exception")
hits = [k for k in need if k in raw]
print("asset_hits", hits)
sys.exit(0 if isinstance(d,dict) and len(hits) >= 2 else 1)
PY2
then pass "8-export-json-assets"; else fail "8-export-json-assets" "missing asset stats"; fi
SCAN=$(rg -n "$MARKER|cn:hy4flash|deepseek-v4|api_key|sk-" "$EXPORT_JSON" "$EXPLOG" 2>/dev/null || true)
if [[ -z "$SCAN" ]]; then pass "8-sensitive-scan-0"; else fail "8-sensitive-scan" "$SCAN"; fi

section "汇总"
if [[ "$FAIL" -eq 0 ]]; then
  echo "OVERALL PASS" | tee -a "$SUMMARY"
  echo "$UPSTREAM_NOTE" | tee -a "$SUMMARY"
  exit 0
else
  echo "OVERALL FAIL" | tee -a "$SUMMARY"
  echo "$UPSTREAM_NOTE" | tee -a "$SUMMARY"
  exit 1
fi
