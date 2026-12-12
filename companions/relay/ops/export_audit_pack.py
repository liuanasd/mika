#!/usr/bin/env python3
"""Read-only, workflow-scoped audit export. No HTTP, subprocess, credentials or device access."""
import argparse
import contextlib
import datetime
import json
import math
import os
import pathlib
import re
import sqlite3
import sys
if __package__:
    from .knowledge_witness import bind_witness, require_witness
else:
    from knowledge_witness import bind_witness, require_witness

DEFAULT_DB = "/mika-relay/data/control.db"
TASK_STATUS = set("QUEUED CLAIMED RUNNING PAUSED_FOR_HUMAN AWAITING_HUMAN VERIFIED_DONE PARTIAL_DONE FALSE_DONE OUT_OF_SCOPE FAILED EXPIRED CANCELLED CANCELED".split())
CANDIDATE_KIND = {"trajectory_fragment", "l2_rule", "general_avoidance", "workflow_proposal"}
TOOLS = set("phone_launch_app phone_open_link phone_observe phone_list_elements phone_scroll phone_swipe phone_tap phone_back phone_type_text phone_press_key phone_screenshot wait end_not_done".split())
RESULTS = set("OK FAILED BLOCKED UNCHANGED NOT_FOUND UNSUPPORTED OUT_OF_SCOPE STALE CANCELLED NO_OP".split())
ERRORS = set("FALSE_DONE OUT_OF_SCOPE MODEL MODEL_WAIT_INACTIVITY_LAST_NET_IO_TIMEOUT MODEL_WAIT_INACTIVITY_LAST_NET_SOCKET_TIMEOUT MAX_STEPS LIMIT_REACHED STEP_LIMIT HTTP_429 HTTP_502 NET_IO_TIMEOUT ACTIVITY_SWITCH_NOT_CONFIRMED".split())
WORKER = {"distilled", "failed", "pending", "skipped", "processing", "ignored", "ineligible"}
TAXONOMY = {"business", "execution", "contract"}
EXCEPTIONS = {"popup", "ad", "captcha", "login_expired", "risk_control", "network"}
POLICIES = {"stop_report":"停止并报告。", "retry_local":"仅在本地条件允许时重试。", "fallback_slow":"按已批准的慢路径重新观察。", "block_negative":"拒绝负向条件。"}
RECOVERIES = {"dismiss_tap":"仅在既有安全门禁允许时关闭弹窗。", "back_retry":"在原有边界内返回并重试。", "need_human":"暂停并等待人工处理。", "abort":"停止本轮。"}
SOFT_GUARD = "当前已在目标页，严禁重复调用 phone_open_link，请直接 phone_observe 或滚动。"
# Only entire phrases from code, never substrings of free text, are safe to export verbatim.
PUBLIC_HINTS = frozenset(list(POLICIES.values()) + list(RECOVERIES.values()) + [SOFT_GUARD])
SLUG = re.compile(r"[a-z][a-z0-9_]{0,63}")
TASK_ID = re.compile(r"task_[A-Za-z0-9_-]{25}")
CAND_ID = re.compile(r"cand_[A-Za-z0-9_-]{24}")
OTHER = "OTHER"
def listed(x, choices):
    return x if isinstance(x, str) and x in choices else OTHER
def safe_id(x, regex):
    return x if isinstance(x, str) and regex.fullmatch(x) and not re.search(r"\d{9,}",x) else None
def n(x, top=1_000_000_000):
    if type(x) in (int, float) and math.isfinite(x) and 0 <= x <= top:
        return x
    return None
def mean(seq):
    seq = [v for v in seq if v is not None]
    return round(sum(seq) / len(seq), 3) if seq else None
def safe_hint(raw, key, vocab):
    if raw in PUBLIC_HINTS:
        return raw, "vetted_literal"
    # Synthesize from a finite vocabulary; operators' arbitrary hints, even approved ones, can contain private content.
    return vocab.get(key,"未导出自由文本。"), "normalized_from_policy"
def checked_int(x, top=2_147_483_647):
    return x if type(x) is int and 0 <= x <= top else None
def open_ro(db):
    # Hard isolation: training drafts and promote/rollback never share this handle.
    # SQLite URI mode=ro rejects writes even before query_only.
    path = pathlib.Path(db).resolve(strict=True)
    if not path.is_file() or not hasattr(os,'geteuid') or os.geteuid() != path.stat().st_uid:
        raise ValueError("run as the database owner")
    con = sqlite3.connect(path.as_uri()+"?mode=ro",uri=True, timeout=5)
    con.row_factory = sqlite3.Row
    bind_witness(con)
    con.execute("PRAGMA busy_timeout=5000")
    con.execute("PRAGMA synchronous=NORMAL")
    con.execute("PRAGMA temp_store=MEMORY")
    con.execute("PRAGMA query_only=ON")
    return con
def effective_rules(con, workflow, tenant):
    # Only trusted column names in these queries. Do not select spec_json, fingerprints or workflow bodies.
    common = "app_package,page_anchor,version,status"
    output = {"workflow_contract_versions":[n(r[0]) for r in con.execute("""
        SELECT w.version FROM control_workflows w WHERE w.id=? AND w.active=1
        AND EXISTS (SELECT 1 FROM control_knowledge_current_consent k WHERE k.workflow_id=w.id
            AND k.workflow_version=w.version AND k.tenant_id=? AND k.purpose='audit_export')
        ORDER BY w.version""",(workflow,tenant))]}
    scopes = {}
    def base(row):
        ref = scopes.setdefault((row["app_package"],row["page_anchor"]),len(scopes)+1)
        return {"scope_ref":"scope_"+str(ref),"version":checked_int(row["version"]),"status":listed(row["status"],{"active","canary"})}
    for tab,cols in [("completion_specs",""),("golden_trajectories",""),("error_taxonomy",",error_code,category,action_policy,hint_text"),("exception_playbooks",",exception_type,recovery_action,recovery_hint,priority")]:
        rows=con.execute("SELECT "+common+cols+" FROM "+tab+""" item
            WHERE item.workflow_id=? AND item.tenant_id=? AND item.status IN ('active','canary')
            AND EXISTS (SELECT 1 FROM control_knowledge_live_reviews a
            JOIN control_knowledge_current_consent audit ON audit.task_id=a.source_task AND audit.purpose='audit_export'
            AND audit.app_package=a.app_package AND audit.app_version=a.app_version
            WHERE a.asset_type=? AND a.asset_id=item.id AND a.asset_version=item.version
            AND a.stage=item.status AND a.reviewed_at=item.approved_at AND a.candidate_id=item.source_cand_id
            AND a.tenant_id=item.tenant_id)
            ORDER BY app_package,page_anchor,version,id LIMIT 100""",(workflow,tenant,tab))
        result=[]
        for row in rows:
            i=base(row)
            if tab=="error_taxonomy":
                pol=listed(row["action_policy"],POLICIES)
                hint,source=safe_hint(row["hint_text"],pol,POLICIES)
                i.update(error_code=listed(row["error_code"],ERRORS),category=listed(row["category"],TAXONOMY),action_policy=pol,hint_text=hint,hint_representation=source)
            elif tab=="exception_playbooks":
                act=listed(row["recovery_action"],RECOVERIES)
                hint,source=safe_hint(row["recovery_hint"],act,RECOVERIES)
                i.update(exception_type=listed(row["exception_type"],EXCEPTIONS),recovery_action=act,recovery_hint=hint,hint_representation=source,priority=checked_int(row["priority"]))
            # completion_specs / golden_trajectories: metadata only; never export free-text JSON bodies.
            result.append(i)
        output[tab]=result
    return output
def export(con, workflow, limit, tenant):
    if not tenant or tenant in ("global","default") or not con.in_transaction:
        raise ValueError("explicit tenant and read transaction required")
    require_witness(con)
    if not SLUG.fullmatch(workflow) or re.search(r"\d{6,}",workflow) or not (1 <= limit <= 200):
        raise ValueError("invalid workflow or sample limit")
    if not con.execute("""SELECT 1 FROM control_knowledge_current_consent k
            WHERE k.workflow_id=? AND k.tenant_id=? AND k.purpose='audit_export' LIMIT 1""",
            (workflow,tenant)).fetchone():
        raise LookupError("no authorized audit scope")
    # Never fetch raw report, prompt, nodes/labels, user input, per-step model responses or candidate payload.
    rows = con.execute("""
      SELECT t.id,t.status,t.step_count,t.claimed_at,f.stored_at,f.error_code,f.worker_status,
             json_extract(CASE WHEN json_valid(f.report) THEN f.report END,'$.diagnostics.llm_steps') AS llm,
             json_extract(CASE WHEN json_valid(f.report) THEN f.report END,'$.diagnostics.image_steps_ratio') AS ratio,
             json_extract(CASE WHEN json_valid(f.report) THEN f.report END,'$.diagnostics.total_prompt_tokens') AS tokens,
             json_array_length(CASE WHEN json_valid(f.report) THEN f.report END,'$.checkpoints') AS ck
        FROM control_tasks t JOIN control_feedback f ON f.task_id=t.id
        JOIN control_knowledge_current_consent k ON k.task_id=t.id AND k.purpose='audit_export'
         AND k.app_package=f.package_name AND k.app_version=f.target_app_version
       WHERE t.workflow_id=? AND t.tenant_id=? ORDER BY t.created_at DESC,t.id ASC LIMIT ?
    """,(workflow, tenant, limit))
    traces=[]
    for row in rows:
        start, end = row["claimed_at"], row["stored_at"]
        duration=checked_int(end-start,31_536_000) if type(start) is int and start>0 and type(end) is int else None
        acts=[]
        # Extract only known enums; never ship tool arguments, replies, screen or arbitrary textual codes.
        qq="""SELECT CASE WHEN j.type='object' THEN json_extract(j.value,'$.tool') END AS tool,
                     CASE WHEN j.type='object' THEN json_extract(j.value,'$.code') END AS code
                FROM control_feedback f, json_each(CASE WHEN json_valid(f.report) THEN f.report END,'$.actions') j
               WHERE f.task_id=? ORDER BY CAST(j.key AS INTEGER) LIMIT 100"""
        for a in con.execute(qq,(row["id"],)):
            acts.append([listed(a["tool"],TOOLS),listed(a["code"],RESULTS)])
        tr={"task_id":safe_id(row["id"], TASK_ID),"status":listed(row["status"],TASK_STATUS),"steps":checked_int(row["step_count"]),
            "latency_sec":duration,"llm_steps":checked_int(row["llm"]),"prompt_tokens":checked_int(row["tokens"],1_000_000_000),"image_step_ratio":n(row["ratio"],1),
            "checkpoints_seen":checked_int(row["ck"],24),"actions":acts,"worker_status":listed(row["worker_status"],WORKER) if row["worker_status"] else None,
            "error_code":listed(row["error_code"],ERRORS) if row["error_code"] else None}
        traces.append(tr)
    den = sum(tr["llm_steps"] for tr in traces if tr["llm_steps"] is not None and tr["image_step_ratio"] is not None)
    num = sum(tr["llm_steps"]*tr["image_step_ratio"] for tr in traces if tr["llm_steps"] is not None and tr["image_step_ratio"] is not None)
    stats={"total_runs":len(traces),"verified_done":sum(tr["status"]=="VERIFIED_DONE" for tr in traces),
           "false_done":sum(tr["status"]=="FALSE_DONE" for tr in traces),"avg_steps":mean([t["steps"] for t in traces]),
           "avg_latency_sec":mean([t["latency_sec"] for t in traces]),"avg_prompt_tokens":mean([t["prompt_tokens"] for t in traces]),
           "image_step_ratio":round(num/den,6) if den else None,
           "latency_samples":sum(t["latency_sec"] is not None for t in traces),"prompt_samples":sum(t["prompt_tokens"] is not None for t in traces),"image_ratio_llm_steps":den}
    qualified=[]
    reviewable="""SELECT a.candidate_id FROM control_knowledge_reviewable a
       JOIN control_knowledge_current_consent k ON k.task_id=a.source_task AND k.purpose='audit_export'
       AND k.app_package=a.app_package AND k.app_version=a.app_version
       WHERE a.workflow_id=? AND a.tenant_id=?"""
    for r in con.execute("SELECT id,kind,status,base_version,source_task FROM control_candidates WHERE status='candidate' AND id IN ("+reviewable+") ORDER BY created_at DESC,id LIMIT 100",(workflow,tenant)):
        qualified.append({"id":safe_id(r["id"],CAND_ID),"kind":listed(r["kind"],CANDIDATE_KIND),"status":"candidate",
                          "base_version":checked_int(r["base_version"]),"source_task":safe_id(r["source_task"],TASK_ID)})
    pending_assets=[]
    for tab in ("golden_trajectories","completion_specs","error_taxonomy","exception_playbooks"):
        for r in con.execute("SELECT id,status,version,source_cand_id FROM "+tab+" WHERE tenant_id=? AND status='candidate' AND source_cand_id IN ("+reviewable+") ORDER BY created_at DESC,id LIMIT 50",(tenant,workflow,tenant)):
            pending_assets.append({"table":tab,"id":safe_id(r["id"], re.compile(r"(?:gt|cs|et|ep)_[A-Za-z0-9_-]{24}")),
                                   "status":"candidate","version":checked_int(r["version"]),
                                   "source_cand_id":safe_id(r["source_cand_id"],CAND_ID) if r["source_cand_id"] else None})
    active=effective_rules(con,workflow,tenant)
    require_witness(con)
    return {"workflow_id":workflow,"exported_at":datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "window_stats":stats,"current_active_rules":active,
            "pending_candidates":qualified,"pending_typed_assets":pending_assets,"sanitized_traces":traces}
def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--db",default=DEFAULT_DB);p.add_argument("--workflow",required=True);p.add_argument("--limit",type=int,default=20);p.add_argument("--compact",action="store_true")
    p.add_argument("--tenant",required=True)
    a=p.parse_args()
    try:
        with contextlib.closing(open_ro(a.db)) as con:
            con.execute("BEGIN")
            output=export(con,a.workflow,a.limit,a.tenant)
            wire=json.dumps(output,ensure_ascii=False,indent=None if a.compact else 2,separators=(",",":") if a.compact else None,allow_nan=False)
            require_witness(con)
            con.rollback()
        print(wire)
    except (ValueError,LookupError,OSError,sqlite3.Error) as e:
        # Do not echo SQL values, free text, paths or DB content on failures.
        print("audit pack unavailable: "+type(e).__name__,file=sys.stderr)
        return 2
    return 0
if __name__=="__main__":
    sys.exit(main())
