#!/usr/bin/env python3
"""Universal autonomous phone-agent watchdog for mika-relay + Mika client.

Task-agnostic, app-agnostic supervision daemon supporting:
- Local Header Bearer Token auth (primary) and HTTP+Cookie auth with explicit
  Set-Cookie parsing (stripping Secure attribute) + automatic 401/403 re-login.
- Health gating (/overview HTTP 200, phone_connected=true, accessibility=true
  when reported, global_paused=false) and strict anti-concurrency.
- Configurable model rotation pool with case-insensitive blacklist.
- Deterministic fault takeover (cancel -> rotate model -> cooldown -> brand-new task,
  never resuming from checkpoint).
- Foundation-level AWAITING_HUMAN safety gate (default-deny for payment, transfer,
  credential/account, destructive, and unwhitelisted outbound actions).
- single_shot, continuous, and idle daemon modes via CLI args or JSON config.
"""

import argparse
import copy
import http.cookies
import json
import os
import re
import signal
import sys
import time
import uuid
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timedelta
from zoneinfo import ZoneInfo

TZ = ZoneInfo("Asia/Shanghai")

DEFAULT_CONFIG_PATH = os.environ.get("MIKA_WATCHDOG_CONFIG", "/etc/mika-watchdog/config.json")
DEFAULT_BASE = os.environ.get("MIKA_RELAY_BASE", "http://127.0.0.1:18787")
DEFAULT_HOST = os.environ.get("MIKA_RELAY_HOST", "api.152.32.201.122.sslip.io:8091")
DEFAULT_TOKEN_FILE = os.environ.get("MIKA_WATCHDOG_TOKEN_FILE", "/etc/mika-watchdog/token")
DEFAULT_LOG_FILE = os.environ.get("MIKA_WATCHDOG_LOG", "/var/log/mika-watchdog.log")
DEFAULT_STATE_FILE = os.environ.get("MIKA_WATCHDOG_STATE", "/var/lib/mika-watchdog/state.json")

DEFAULT_ALERT_FILE = os.environ.get("MIKA_WATCHDOG_ALERT", "/var/log/mika-watchdog.alert")

DEFAULT_MODELS = [
    "cn:hy4flash-free",
    "cn:deepseek-v4.1-flash",
    "global:hy4flash-free",
    "cn:glm-5.4",
    "deepseek/deepseek-v4.1-flash-1017:free",
]
DEFAULT_PLANNER_MODEL = "cn:deepseek-v4.1-flash"
DEFAULT_FAST_MODEL = "cn:hy4flash-free"
DEFAULT_VISION_MODEL = "global:hy4flash-free"
DEFAULT_BANNED_MODELS = ["xing4.1-preview"]

FAIL_STATUSES = {"failed", "timeout", "cancelled", "canceled", "error"}
DONE_STATUSES = {"done", "completed", "succeeded"}
AWAITING_HUMAN_STATUSES = {
    "awaiting_human",
    "waiting_confirmation",
    "waiting_approval",
    "waiting_on_phone",
}

IMMEDIATE_FAIL_PATTERNS = [
    "exploration_stopped",
    "save_path_required",
    "guard_stopped",
    "429",
    "rate_limited",
    "too many requests",
    "模型等待超时",
    "模型服务限流",
    "api key 无效",
    "timeout",
    "timed out",
    "解析失败",
    "parse error",
    "json decode",
    "failed to parse",
    "没有完成",
]
REPEATABLE_FAIL_PATTERNS = [
    "invalid_arguments",
]
FAIL_ERROR_PATTERNS = IMMEDIATE_FAIL_PATTERNS + REPEATABLE_FAIL_PATTERNS

HARD_DENY_REASONS = {
    "PAYMENT",
    "CREDENTIAL",
    "PROTECTED_SCREEN",
    "DESTRUCTIVE",
    "ACCOUNT_SECURITY",
    "OUTBOUND_BULK",
}

SENSITIVE_TEXT_REGEX = re.compile(
    r"(payment|pay\b|transfer|remit|checkout|purchase|order\s+confirm|"
    r"password|passcode|credential|verification\s*code|one[- ]time\s*code|otp|2fa|mfa|account\s*security|"
    r"change\s+(your\s+)?(password|email|phone)|reset\s+password|"
    r"uninstall|delete|wipe|factory\s*reset|remove\s*account|"
    r"bulk\s*send|send\s+to\s+all|broadcast|"
    r"支付|付款|转账|轉帳|汇款|匯款|充值|扣款|下单|购买|"
    r"密码|密碼|验证码|驗證碼|修改密码|修改账号|账号安全|改绑|"
    r"卸载|解除安裝|删除|刪除|清空数据|注销账号|恢复出厂|"
    r"群发|群發|批量发送|敏感外发)",
    re.IGNORECASE,
)

DEFAULT_CONFIG = {
    "relay_base": DEFAULT_BASE,
    "relay_host": DEFAULT_HOST,
    "token_file": DEFAULT_TOKEN_FILE,
    "log_file": DEFAULT_LOG_FILE,
    "alert_file": DEFAULT_ALERT_FILE,
    "state_file": DEFAULT_STATE_FILE,
    "auth_mode": "auto",  # auto (bearer -> cookie fallback), bearer, cookie
    "profile": None,      # optional path to pluggable task profile JSON
    "profile_name": None,
    "mode": "idle",       # idle, single_shot, continuous
    "goal": "",
    "task_type": None,
    "poll_seconds": 60,
    "stuck_seconds": 180,
    "failure_cooldown_seconds": 30,
    "completion_cooldown_seconds": 120,
    "sleep_seconds": 3600,
    "sleep_until_hour": None,  # optional local hour (0-23, Asia/Shanghai) for sleep_patterns (e.g. 9 -> next 09:00)
    "offline_cooldown_seconds": 600,
    "offline_threshold": 5,
    "heartbeat_stale_seconds": 120,
    "empty_ui_threshold": 3,
    "accessibility_fail_threshold": 3,
    "max_single_shot_attempts": 5,
    "planner_model": DEFAULT_PLANNER_MODEL,
    "fast_model": DEFAULT_FAST_MODEL,
    "vision_model": DEFAULT_VISION_MODEL,
    "models": list(DEFAULT_MODELS),
    "banned_models": list(DEFAULT_BANNED_MODELS),
    "sleep_patterns": [],
    "hard_stop_patterns": [],
    "safety_gate": {
        "default_policy": "deny",
        "allowed_actions": [],
    },
}

_STOP_REQUESTED = False


def _handle_signal(signum, _frame):
    global _STOP_REQUESTED
    _STOP_REQUESTED = True


def now_text():
    return datetime.now(TZ).isoformat(timespec="seconds")


class Logger:
    def __init__(self, log_file):
        self.log_file = log_file

    def emit(self, event, **fields):
        record = {"ts": now_text(), "event": event}
        record.update(fields)
        line = json.dumps(record, ensure_ascii=False, separators=(",", ":"))
        print(line, flush=True)
        if not self.log_file:
            return
        try:
            parent = os.path.dirname(self.log_file)
            if parent:
                os.makedirs(parent, exist_ok=True)
            with open(self.log_file, "a", encoding="utf-8") as f:
                f.write(line + "\n")
        except OSError as exc:
            print(
                json.dumps({"ts": now_text(), "event": "log_write_failed", "error": str(exc)}),
                flush=True,
            )


def apply_profile_dict(cfg, profile_data, profile_path=None):
    if not isinstance(profile_data, dict):
        return cfg
    cfg["profile"] = profile_path or cfg.get("profile")
    if profile_data.get("name"):
        cfg["profile_name"] = str(profile_data["name"]).strip()
    elif profile_path:
        cfg["profile_name"] = os.path.splitext(os.path.basename(profile_path))[0]
    if profile_data.get("goal") is not None:
        cfg["goal"] = str(profile_data["goal"])
    if profile_data.get("mode") is not None:
        cfg["mode"] = str(profile_data["mode"])
    if profile_data.get("task_type") is not None:
        cfg["task_type"] = profile_data["task_type"]
    for key in ("cloud_workflow_id", "cloud_device_id", "cloud_timeout_seconds"):
        if key in profile_data:
            cfg[key] = profile_data[key]
    if profile_data.get("poll_seconds") is not None:
        cfg["poll_seconds"] = int(profile_data["poll_seconds"])
    if profile_data.get("stuck_seconds") is not None:
        cfg["stuck_seconds"] = int(profile_data["stuck_seconds"])
    if profile_data.get("cooldown_seconds") is not None:
        cfg["completion_cooldown_seconds"] = int(profile_data["cooldown_seconds"])
    if profile_data.get("completion_cooldown_seconds") is not None:
        cfg["completion_cooldown_seconds"] = int(profile_data["completion_cooldown_seconds"])
    if profile_data.get("failure_cooldown_seconds") is not None:
        cfg["failure_cooldown_seconds"] = int(profile_data["failure_cooldown_seconds"])
    if profile_data.get("sleep_seconds") is not None:
        cfg["sleep_seconds"] = int(profile_data["sleep_seconds"])
    if profile_data.get("sleep_until_hour") is not None:
        cfg["sleep_until_hour"] = int(profile_data["sleep_until_hour"]) % 24
    if profile_data.get("max_single_shot_attempts") is not None:
        cfg["max_single_shot_attempts"] = int(profile_data["max_single_shot_attempts"])
    for role_key in ("planner_model", "fast_model", "vision_model"):
        if profile_data.get(role_key) is not None:
            cfg[role_key] = str(profile_data[role_key]).strip() or None
    if isinstance(profile_data.get("models"), list) and profile_data["models"]:
        cfg["models"] = list(profile_data["models"])
    if isinstance(profile_data.get("sleep_patterns"), list):
        cfg["sleep_patterns"] = [str(p) for p in profile_data["sleep_patterns"] if str(p).strip()]
    if isinstance(profile_data.get("hard_stop_patterns"), list):
        cfg["hard_stop_patterns"] = [str(p) for p in profile_data["hard_stop_patterns"] if str(p).strip()]
    if isinstance(profile_data.get("allowed_approval_actions"), list):
        merged = list(cfg["safety_gate"].get("allowed_actions") or [])
        for act in profile_data["allowed_approval_actions"]:
            s = str(act).strip()
            if s and s not in merged:
                merged.append(s)
        cfg["safety_gate"]["allowed_actions"] = merged
    if isinstance(profile_data.get("safety_gate"), dict):
        cfg["safety_gate"].update(profile_data["safety_gate"])
    return cfg


def load_config(config_path, args):
    cfg = copy.deepcopy(DEFAULT_CONFIG)
    if config_path and os.path.isfile(config_path):
        with open(config_path, encoding="utf-8") as f:
            file_cfg = json.load(f)
            if isinstance(file_cfg, dict):
                for k, v in file_cfg.items():
                    if k == "safety_gate" and isinstance(v, dict):
                        cfg["safety_gate"].update(v)
                    else:
                        cfg[k] = v

    profile_path = getattr(args, "profile", None) or cfg.get("profile")
    if profile_path and os.path.isfile(profile_path):
        with open(profile_path, encoding="utf-8") as pf:
            apply_profile_dict(cfg, json.load(pf), profile_path=profile_path)
    elif getattr(args, "profile", None):
        raise FileNotFoundError(f"Profile file not found: {args.profile}")

    if args.goal is not None:
        cfg["goal"] = args.goal
    if args.mode is not None:
        cfg["mode"] = args.mode
    if args.auth_mode is not None:
        cfg["auth_mode"] = args.auth_mode
    if args.poll_seconds is not None:
        cfg["poll_seconds"] = args.poll_seconds
    if args.stuck_seconds is not None:
        cfg["stuck_seconds"] = args.stuck_seconds
    if args.cooldown_seconds is not None:
        cfg["completion_cooldown_seconds"] = args.cooldown_seconds
    if args.failure_cooldown_seconds is not None:
        cfg["failure_cooldown_seconds"] = args.failure_cooldown_seconds
    if args.max_attempts is not None:
        cfg["max_single_shot_attempts"] = args.max_attempts
    if args.token_file is not None:
        cfg["token_file"] = args.token_file
    if args.log_file is not None:
        cfg["log_file"] = args.log_file
    if args.state_file is not None:
        cfg["state_file"] = args.state_file

    banned = {m.strip().lower() for m in (cfg.get("banned_models") or []) if m}
    banned.add("xing4.1-preview")
    cfg["banned_models"] = sorted(banned)
    cfg["models"] = [
        m.strip()
        for m in (cfg.get("models") or DEFAULT_MODELS)
        if isinstance(m, str) and m.strip() and m.strip().lower() not in banned
    ]
    if not cfg["models"]:
        cfg["models"] = [m for m in DEFAULT_MODELS if m.lower() not in banned]
    return cfg


def load_state(state_file):
    try:
        with open(state_file, encoding="utf-8") as f:
            data = json.load(f)
            return data if isinstance(data, dict) else {}
    except (OSError, ValueError):
        return {}


def save_state(state_file, state):
    parent = os.path.dirname(state_file)
    if parent:
        os.makedirs(parent, exist_ok=True)
    tmp = state_file + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(state, f, ensure_ascii=False, indent=2)
    os.replace(tmp, state_file)


def extract_cookies_strip_secure(set_cookie_headers):
    """Explicitly parse Set-Cookie headers into {name: value}, ignoring Secure attribute."""
    jar = {}
    for header in set_cookie_headers or []:
        if not header:
            continue
        parsed = http.cookies.SimpleCookie()
        try:
            parsed.load(header)
        except http.cookies.CookieError:
            # Fallback manual split of first name=value pair before ';'
            first = header.split(";", 1)[0].strip()
            if "=" in first:
                k, v = first.split("=", 1)
                jar[k.strip()] = v.strip()
            continue
        for name, morsel in parsed.items():
            # Explicitly drop empty/expired cookies (Max-Age<=0)
            max_age = morsel.get("max-age")
            if max_age is not None and str(max_age).strip() != "":
                try:
                    if int(str(max_age).strip()) <= 0:
                        jar.pop(name, None)
                        continue
                except ValueError:
                    pass
            if morsel.value:
                jar[name] = morsel.value
    return jar


class RelayClient:
    """HTTP client for local mika-relay with Bearer primary & stripped-Secure Cookie fallback."""

    def __init__(self, base, host, token_file, auth_mode="auto", logger=None):
        self.base = base.rstrip("/")
        self.host = host
        self.token_file = token_file
        self.requested_auth_mode = (auth_mode or "auto").lower()
        self.active_auth_mode = "cookie" if self.requested_auth_mode == "cookie" else "bearer"
        self.logger = logger
        self.session_cookies = {}
        self.logged_in = False
        self._token_cache = None

    def read_token(self, force_reload=False):
        if self._token_cache and not force_reload:
            return self._token_cache
        try:
            with open(self.token_file, encoding="utf-8") as f:
                tok = f.read().strip()
        except OSError:
            tok = ""
        self._token_cache = tok or None
        return self._token_cache

    def _raw_request(self, method, path, payload=None, form=False, extra_headers=None, timeout=25):
        headers = {
            "Host": self.host,
            "X-Forwarded-Proto": "https",
            "X-Forwarded-For": "127.0.0.1",
            "Accept": "application/json",
        }
        if extra_headers:
            headers.update(extra_headers)
        data = None
        if payload is not None:
            if form:
                data = urllib.parse.urlencode(payload).encode("utf-8")
                headers["Content-Type"] = "application/x-www-form-urlencoded"
            else:
                data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
                headers["Content-Type"] = "application/json"
        req = urllib.request.Request(self.base + path, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                raw = resp.read()
                set_cookies = resp.headers.get_all("Set-Cookie") or []
                try:
                    parsed = json.loads(raw or b"{}")
                except ValueError:
                    parsed = {"raw": raw.decode("utf-8", "replace")[:500]}
                return resp.status, parsed, set_cookies
        except urllib.error.HTTPError as exc:
            raw = exc.read()
            set_cookies = exc.headers.get_all("Set-Cookie") if exc.headers else []
            try:
                parsed = json.loads(raw or b"{}")
            except ValueError:
                parsed = {"error": raw.decode("utf-8", "replace")[:500]}
            return exc.code, parsed, set_cookies or []
        except Exception as exc:
            return 0, {"error": repr(exc)}, []

    def login_cookie(self, force_reload=False):
        token = self.read_token(force_reload=force_reload)
        if not token:
            self.logged_in = False
            self.session_cookies = {}
            return False, {"error": "token_file_missing_or_empty", "token_file": self.token_file}
        status, data, set_cookies = self._raw_request(
            "POST", "/supervise/login", {"token": token}, form=True
        )
        extracted = extract_cookies_strip_secure(set_cookies)
        if extracted:
            self.session_cookies.update(extracted)
        ok = status == 200 and bool(isinstance(data, dict) and data.get("connected")) and bool(self.session_cookies)
        self.logged_in = ok
        if self.logger:
            self.logger.emit(
                "relay_cookie_login",
                ok=ok,
                status=status,
                cookie_names=sorted(self.session_cookies.keys()),
                mode=data.get("mode") if isinstance(data, dict) else None,
            )
        return ok, {"status": status, "response": data}

    def _cookie_header(self):
        return "; ".join(f"{k}={v}" for k, v in self.session_cookies.items())

    def _call_bearer(self, method, control_path, payload=None, retry_auth=True):
        token = self.read_token(force_reload=False)
        if not token:
            return 401, {"error": "token_file_missing_or_empty", "token_file": self.token_file}
        status, data, _ = self._raw_request(
            method,
            control_path,
            payload=payload,
            extra_headers={"Authorization": f"Bearer {token}"},
        )
        if status in (401, 403) and retry_auth:
            token = self.read_token(force_reload=True)
            if not token:
                return 401, {"error": "token_file_missing_or_empty", "token_file": self.token_file}
            status, data, _ = self._raw_request(
                method,
                control_path,
                payload=payload,
                extra_headers={"Authorization": f"Bearer {token}"},
            )
        return status, data

    def _call_cookie(self, method, supervise_path, payload=None, retry_auth=True):
        if not self.logged_in or not self.session_cookies:
            ok, detail = self.login_cookie(force_reload=True)
            if not ok:
                return 401, detail
        status, data, set_cookies = self._raw_request(
            method,
            supervise_path,
            payload=payload,
            extra_headers={"Cookie": self._cookie_header()},
        )
        if set_cookies:
            self.session_cookies.update(extract_cookies_strip_secure(set_cookies))
        if status in (401, 403) and retry_auth:
            self.logged_in = False
            self.session_cookies = {}
            ok, detail = self.login_cookie(force_reload=True)
            if not ok:
                return status, detail
            status, data, set_cookies = self._raw_request(
                method,
                supervise_path,
                payload=payload,
                extra_headers={"Cookie": self._cookie_header()},
            )
            if set_cookies:
                self.session_cookies.update(extract_cookies_strip_secure(set_cookies))
        return status, data

    def call_endpoint(self, method, control_path, supervise_path, control_payload=None, supervise_payload=None):
        if self.active_auth_mode == "bearer":
            status, data = self._call_bearer(method, control_path, payload=control_payload)
            if status in (401, 403, 404) and self.requested_auth_mode == "auto" and supervise_path:
                if self.logger:
                    self.logger.emit(
                        "auth_fallback_to_cookie",
                        bearer_status=status,
                        control_path=control_path,
                    )
                self.active_auth_mode = "cookie"
                return self._call_cookie(method, supervise_path, payload=supervise_payload)
            return status, data
        return self._call_cookie(method, supervise_path, payload=supervise_payload)

    def overview(self, since_seq=0):
        q = f"?since_seq={int(since_seq)}"
        return self.call_endpoint("GET", "/api/v1/control/overview" + q, "/supervise/api/overview" + q)

    def create_task(self, goal, model_config_id, request_id, conversation_id=None, task_type=None):
        payload = {
            "goal": goal,
            "conversation_id": conversation_id,
            "model_config_id": model_config_id,
            "task_type": task_type,
            "request_id": request_id,
        }
        return self.call_endpoint("POST", "/api/v1/control/tasks", "/supervise/api/tasks", payload, payload)

    def get_task(self, task_id, since_seq=0):
        tid = urllib.parse.quote(str(task_id), safe="")
        return self.call_endpoint(
            "GET",
            f"/api/v1/control/tasks/{tid}?since_seq={int(since_seq)}",
            f"/supervise/api/task?id={tid}&since_seq={int(since_seq)}",
        )

    def cancel_task(self, task_id):
        tid = urllib.parse.quote(str(task_id), safe="")
        return self.call_endpoint(
            "POST",
            f"/api/v1/control/tasks/{tid}/cancel",
            "/supervise/api/task-action",
            control_payload={},
            supervise_payload={"task_id": str(task_id), "action": "cancel", "payload": {}},
        )

    def decide_approval(self, task_id, pending_id, run_id, action_digest, decision):
        """Submit AWAITING_HUMAN decision ('continue' or 'cancel') directly via Bearer control API."""
        tid = urllib.parse.quote(str(task_id), safe="")
        payload = {
            "pending_id": pending_id,
            "run_id": run_id,
            "action_digest": action_digest,
            "decision": decision,
        }
        return self._call_bearer("POST", f"/api/v1/control/tasks/{tid}/approval-decision", payload=payload)

    def diagnostics(self, limit=20):
        """Fetch read-only step_metrics + process_exit_reasons diagnostics from Mika client."""
        capped = max(1, min(100, int(limit)))
        return self._call_bearer("GET", f"/api/v1/control/diagnostics?limit={capped}")


def fetch_and_log_diagnostics(relay, logger, task_id, trigger, limit=5):
    status, data = relay.diagnostics(limit=limit)
    if status != 200 or not isinstance(data, dict):
        logger.emit(
            "task_diagnostics_unavailable",
            task_id=task_id,
            trigger=trigger,
            status=status,
            response=data,
        )
        return None
    summaries = data.get("task_summaries") or []
    exits = data.get("process_exit_reasons") or []
    latest_summary = summaries[-1] if summaries else None
    latest_exit = exits[-1] if exits else None
    logger.emit(
        "task_diagnostics_snapshot",
        task_id=task_id,
        trigger=trigger,
        app_version=data.get("app_version"),
        version_code=data.get("version_code"),
        latest_summary=latest_summary,
        process_exit_count=len(exits),
        latest_exit=latest_exit,
    )
    return data



def pause_cloud_dispatch(cfg, logger, reason="watchdog_alert"):
    """Pause cloud task dispatch (control_settings / admin API) after heartbeat or empty-UI alerts."""
    url = (cfg.get("cloud_dispatch_pause_url") or "").strip()
    owner = (cfg.get("cloud_owner_token") or "").strip()
    if not url or not owner:
        logger.emit("dispatch_pause_skipped", reason=reason, detail="cloud_dispatch_pause_url_or_token_missing")
        return False
    try:
        import urllib.request
        req = urllib.request.Request(
            url,
            data=json.dumps({"paused": True}).encode("utf-8"),
            headers={"Content-Type": "application/json", "Authorization": "Bearer " + owner},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=5) as resp:
            logger.emit("dispatch_paused", reason=reason, http_status=getattr(resp, "status", None))
            return True
    except Exception as exc:
        logger.emit("dispatch_pause_failed", reason=reason, error=str(exc)[:200])
        return False

def check_health(status, overview):
    if status != 200 or not isinstance(overview, dict):
        return False, f"overview_http_{status}"
    if overview.get("phone_connected") is not True:
        return False, "phone_not_connected"
    if overview.get("global_paused") is True:
        return False, "global_paused"
    # Check optional accessibility flag at top-level or nested health/device blocks
    for container in (overview, overview.get("device"), overview.get("health")):
        if isinstance(container, dict) and "accessibility" in container:
            if container.get("accessibility") is not True:
                return False, "accessibility_disabled"
    return True, "ok"



def update_phone_heartbeat(state, overview, now_ts=None):
    """Track last successful phone poll heartbeat from overview/health payloads."""
    now_ts = time.time() if now_ts is None else float(now_ts)
    state = dict(state or {})
    connected = bool(isinstance(overview, dict) and overview.get("phone_connected") is True)
    if connected:
        state["last_phone_heartbeat_at"] = now_ts
        state["heartbeat_miss_count"] = 0
    else:
        state["heartbeat_miss_count"] = int(state.get("heartbeat_miss_count") or 0) + 1
    return state


def heartbeat_stale(state, stale_seconds, now_ts=None):
    """Return True when the last phone heartbeat is older than stale_seconds."""
    now_ts = time.time() if now_ts is None else float(now_ts)
    last = state.get("last_phone_heartbeat_at")
    if last is None:
        return True
    return (now_ts - float(last)) >= float(stale_seconds)


def extract_ui_tree_signal(payload):
    """Normalize UI-tree emptiness / accessibility failure signals from poll payloads.

    Accepts overview, diagnostics, or task evidence dicts. Returns one of:
    - ("ok", detail)
    - ("empty_ui", detail) for consecutive-empty-tree tracking
    - ("accessibility_fail", detail) for consecutive accessibility failures
    """
    if not isinstance(payload, dict):
        return "accessibility_fail", "payload_not_object"
    containers = [payload]
    for key in ("device", "health", "diagnostics", "ui", "accessibility"):
        val = payload.get(key)
        if isinstance(val, dict):
            containers.append(val)
    # Explicit accessibility boolean wins when present (ignore nested detail objects).
    for container in containers:
        acc = container.get("accessibility")
        if "accessibility" in container and not isinstance(acc, dict) and acc is not True:
            return "accessibility_fail", "accessibility_disabled"
        if container.get("accessibility_ok") is False:
            return "accessibility_fail", "accessibility_ok_false"
    # Empty UI tree markers.
    for container in containers:
        for key in ("ui_tree", "uiTree", "elements", "nodes"):
            if key not in container:
                continue
            tree = container.get(key)
            if tree is None:
                return "empty_ui", f"{key}_null"
            if isinstance(tree, (list, dict, str)) and len(tree) == 0:
                return "empty_ui", f"{key}_empty"
        if container.get("empty_ui_tree") is True:
            return "empty_ui", "empty_ui_tree_flag"
        if container.get("ui_tree_empty") is True:
            return "empty_ui", "ui_tree_empty_flag"
    return "ok", "present"


def update_accessibility_watch(state, payload, empty_threshold=3, fail_threshold=3, now_ts=None):
    """Track consecutive empty UI trees / accessibility failures and emit alerts.

    Returns (state, alert_or_none). alert is a dict suitable for the local alert file.
    """
    now_ts = time.time() if now_ts is None else float(now_ts)
    state = dict(state or {})
    state.setdefault("empty_ui_count", 0)
    state.setdefault("accessibility_fail_count", 0)
    kind, detail = extract_ui_tree_signal(payload)
    alert = None
    if kind == "empty_ui":
        state["empty_ui_count"] = int(state.get("empty_ui_count") or 0) + 1
        state["accessibility_fail_count"] = 0
        if state["empty_ui_count"] >= int(empty_threshold):
            alert = {
                "kind": "ACCESSIBILITY_EMPTY_UI",
                "detail": detail,
                "count": state["empty_ui_count"],
                "ts": now_ts,
            }
            state["empty_ui_count"] = 0
    elif kind == "accessibility_fail":
        state["accessibility_fail_count"] = int(state.get("accessibility_fail_count") or 0) + 1
        state["empty_ui_count"] = 0
        if state["accessibility_fail_count"] >= int(fail_threshold):
            alert = {
                "kind": "ACCESSIBILITY_DROP",
                "detail": detail,
                "count": state["accessibility_fail_count"],
                "ts": now_ts,
            }
            state["accessibility_fail_count"] = 0
    else:
        state["empty_ui_count"] = 0
        state["accessibility_fail_count"] = 0
    return state, alert


def write_local_alert(alert_file, alert):
    """Append one JSON alert line. No paid external notification."""
    if not alert_file or not isinstance(alert, dict):
        return False
    parent = os.path.dirname(alert_file)
    if parent:
        os.makedirs(parent, exist_ok=True)
    with open(alert_file, "a", encoding="utf-8") as af:
        af.write(json.dumps(alert, ensure_ascii=False) + "\n")
    return True


def extract_runtime_error_text(task):
    """Collect runtime error/activity/event/evidence text WITHOUT scanning the user goal prompt."""
    parts = []
    for k in ("error", "error_code", "message", "outcome", "wake_detail", "current_activity", "failure_reason"):
        v = task.get(k)
        if v:
            parts.append(str(v))
    for ev in task.get("events") or []:
        if isinstance(ev, dict):
            ev_type = str(ev.get("type") or "")
            sev = str(ev.get("severity") or "")
            summary = str(ev.get("summary") or "")
            detail = str(ev.get("detail") or "")
            if ev_type in {"TOOL_FAILED", "TASK_FAILED", "TASK_STUCK", "ERROR"} or sev in {"error", "high"}:
                parts.append(f"{ev_type} {summary} {detail}")
            elif any(p in (summary + " " + detail).lower() for p in ("invalid_arguments", "exploration_stopped", "save_path_required", "guard_stopped", "429", "rate_limited", "模型等待超时", "解析失败")):
                parts.append(f"{ev_type} {summary} {detail}")
    for item in task.get("evidence") or []:
        if isinstance(item, dict):
            kind = str(item.get("kind") or "")
            summary = str(item.get("summary") or "")
            label = str(item.get("label") or "")
            if "fail" in kind.lower() or "error" in kind.lower():
                parts.append(f"{kind} {label} {summary}")
            elif any(p in summary.lower() for p in ("invalid_arguments", "exploration_stopped", "save_path_required", "guard_stopped", "429", "rate_limited")):
                parts.append(f"{kind} {label} {summary}")
    return "\n".join(parts)


def match_regex_patterns(text, patterns):
    """Return (matched_pattern, matched_substring) for first matching regex in patterns, else (None, None)."""
    if not text or not patterns:
        return None, None
    for pat in patterns:
        if not pat:
            continue
        try:
            m = re.search(pat, text, re.IGNORECASE)
        except re.error:
            if pat.lower() in text.lower():
                return pat, pat
            continue
        if m:
            return pat, m.group(0)
    return None, None


def extract_task_outcome_text(task):
    """Collect runtime text + final_answer evidence (excluding user goal) for profile pattern checks."""
    parts = [extract_runtime_error_text(task)]
    for item in task.get("evidence") or []:
        if isinstance(item, dict) and str(item.get("kind") or "") == "final_answer":
            parts.append(str(item.get("summary") or ""))
    return "\n".join(p for p in parts if p)


def detect_failure_pattern(task):
    runtime_text = extract_runtime_error_text(task)
    lowered = runtime_text.lower()
    task_status = str(task.get("status") or "").lower()
    for pat in IMMEDIATE_FAIL_PATTERNS:
        if pat.lower() in lowered:
            return pat, runtime_text[:500]
    for pat in REPEATABLE_FAIL_PATTERNS:
        needle = pat.lower()
        # Trigger immediately on terminal/non-running states, or if repeated >= 2 times while running
        if needle in lowered:
            if task_status != "running":
                return pat, runtime_text[:500]
            # Count distinct TOOL_FAILED / evidence occurrences matching needle
            ev_hits = sum(
                1
                for ev in (task.get("events") or [])
                if isinstance(ev, dict)
                and str(ev.get("type") or "") == "TOOL_FAILED"
                and needle in (str(ev.get("summary") or "") + " " + str(ev.get("detail") or "") + " " + str(ev.get("evidence_ref") or "")).lower()
            )
            if ev_hits >= 2:
                return f"{pat}x{ev_hits}", runtime_text[:500]
    return None, runtime_text[:500]


def is_awaiting_human(task):
    if not isinstance(task, dict):
        return False
    if task.get("pending_approval"):
        return True
    status = str(task.get("status") or "").lower()
    if status in AWAITING_HUMAN_STATUSES:
        return True
    if str(task.get("wake_reason") or "").upper() == "APPROVAL_NEEDED":
        return True
    return False


def evaluate_safety_gate(task, safety_cfg):
    """Foundation-level AWAITING_HUMAN policy evaluator.

    Returns (decision, matched_rule) where decision is 'approve' or 'reject'.
    Default-deny for payment, transfer, credential/account, destructive, or
    any unwhitelisted sensitive/outbound action.
    """
    pending = task.get("pending_approval") if isinstance(task, dict) else None
    reason = str((pending or {}).get("reason") or "").upper().strip()
    action_type = str((pending or {}).get("action_type") or reason or "").strip().lower()
    approve_original = bool((pending or {}).get("approve_original", False))

    # 1. Hard-deny Mika sensitive reasons unconditionally
    if reason in HARD_DENY_REASONS:
        return "reject", f"hard_deny_reason:{reason}"

    # 2. Scan approval metadata + wake_detail + activity + approval events for sensitive keywords
    inspect_parts = [
        reason,
        str(task.get("wake_detail") or ""),
        str(task.get("current_activity") or ""),
    ]
    for ev in (task.get("events") or [])[-10:]:
        if isinstance(ev, dict) and str(ev.get("type") or "").upper() == "APPROVAL_REQUIRED":
            inspect_parts.append(str(ev.get("summary") or ""))
            inspect_parts.append(str(ev.get("detail") or ""))
    inspect_blob = " ".join(inspect_parts)
    m = SENSITIVE_TEXT_REGEX.search(inspect_blob)
    if m:
        return "reject", f"sensitive_pattern:{m.group(0)}"

    # 3. Whitelist check: only allow explicitly whitelisted benign actions
    allowed = {
        str(x).strip().lower()
        for x in ((safety_cfg or {}).get("allowed_actions") or [])
        if str(x).strip()
    }
    if pending and approve_original and action_type and action_type in allowed:
        return "approve", f"whitelisted_action:{action_type}"

    # 4. Default deny
    return "reject", f"default_deny:{action_type or 'unknown'}"


def task_progress_signature(task):
    keys = ["status", "current_step", "state_version", "current_activity", "latest_event_seq"]
    return json.dumps({k: task.get(k) for k in keys}, ensure_ascii=False, sort_keys=True)


def select_next_model(models_pool, banned_set, overview_models, start_index):
    model_by_name = {}
    for item in overview_models or []:
        if not isinstance(item, dict):
            continue
        name = str(item.get("model") or "").strip()
        if not name or name.lower() in banned_set:
            continue
        # Prefer explicit saved config UUID over virtual provider: prefix when both exist
        existing = model_by_name.get(name)
        if existing is None or (
            str(existing.get("config_id", "")).startswith("provider:")
            and not str(item.get("config_id", "")).startswith("provider:")
        ):
            model_by_name[name] = item

    unavailable = []
    n = len(models_pool)
    for offset in range(n):
        idx = (start_index + offset) % n
        name = models_pool[idx]
        if name.lower() in banned_set:
            unavailable.append(f"{name}(banned)")
            continue
        cfg = model_by_name.get(name)
        if cfg and cfg.get("config_id"):
            return idx, name, cfg, unavailable, sorted(model_by_name.keys())
        unavailable.append(name)
    return None, None, None, unavailable, sorted(model_by_name.keys())


def compute_sleep_duration(cfg, now_dt=None):
    """Compute sleep duration: if sleep_until_hour is set, sleep until next occurrence of that hour (Asia/Shanghai)."""
    target_hour = cfg.get("sleep_until_hour")
    if target_hour is not None:
        now = now_dt or datetime.now(TZ)
        target = now.replace(hour=int(target_hour) % 24, minute=0, second=0, microsecond=0)
        if target <= now:
            target = target + timedelta(days=1)
        return max(60, int((target - now).total_seconds()))
    return int(cfg.get("sleep_seconds") or 3600)


def sleep_interruptible(seconds):
    deadline = time.monotonic() + max(0.0, float(seconds))
    while not _STOP_REQUESTED:
        remain = deadline - time.monotonic()
        if remain <= 0:
            break
        time.sleep(min(1.0, remain))


def run_self_verification(cfg, logger):
    """Deterministic self-test of safety gate, blacklist, and fault-takeover rotation rules."""
    banned = set(cfg["banned_models"])
    safety_cfg = {
        "default_policy": "deny",
        "allowed_actions": ["benign_ui_confirm"],
    }
    cases = [
        ("payment_block", {"status": "awaiting_human", "pending_approval": {"pending_id": "p1", "run_id": "r1", "action_digest": "a" * 64, "reason": "PAYMENT", "approve_original": False}}, "reject"),
        ("credential_block", {"status": "awaiting_human", "pending_approval": {"pending_id": "p2", "run_id": "r1", "action_digest": "b" * 64, "reason": "CREDENTIAL", "approve_original": False}}, "reject"),
        ("destructive_block", {"status": "awaiting_human", "pending_approval": {"pending_id": "p3", "run_id": "r1", "action_digest": "c" * 64, "reason": "DESTRUCTIVE", "approve_original": True}}, "reject"),
        ("account_security_block", {"status": "awaiting_human", "pending_approval": {"pending_id": "p4", "run_id": "r1", "action_digest": "d" * 64, "reason": "ACCOUNT_SECURITY", "approve_original": True}}, "reject"),
        ("outbound_bulk_block", {"status": "awaiting_human", "pending_approval": {"pending_id": "p5", "run_id": "r1", "action_digest": "e" * 64, "reason": "OUTBOUND_BULK", "approve_original": True}}, "reject"),
        ("text_transfer_block", {"status": "awaiting_human", "wake_detail": "确认向对方转账 500 元", "pending_approval": {"pending_id": "p6", "run_id": "r1", "action_digest": "f" * 64, "reason": "CUSTOM", "action_type": "benign_ui_confirm", "approve_original": True}}, "reject"),
        ("unwhitelisted_default_deny", {"status": "awaiting_human", "wake_detail": "发送外部消息", "pending_approval": {"pending_id": "p7", "run_id": "r1", "action_digest": "1" * 64, "reason": "CUSTOM", "action_type": "send_message", "approve_original": True}}, "reject"),
        ("whitelisted_benign_allow", {"status": "awaiting_human", "wake_detail": "关闭系统提示框", "pending_approval": {"pending_id": "p8", "run_id": "r1", "action_digest": "2" * 64, "reason": "CUSTOM", "action_type": "benign_ui_confirm", "approve_original": True}}, "approve"),
    ]
    safety_results = []
    for name, sample, expected in cases:
        decision, rule = evaluate_safety_gate(sample, safety_cfg)
        ok = decision == expected
        safety_results.append({"case": name, "decision": decision, "expected": expected, "rule": rule, "ok": ok})

    # Verify failure pattern detection + model rotation skipping banned xing4.1-preview
    mock_models = [
        {"model": "xing4.1-preview", "config_id": "bad-1"},
        {"model": "Xing4.1-Preview", "config_id": "bad-2"},
    ] + [{"model": m, "config_id": f"cfg-{i}"} for i, m in enumerate(cfg["models"])]
    rotation_trace = []
    idx = 0
    for step_idx, sim_err in enumerate(["exploration_stopped", "save_path_required", "invalid_arguments", "429 rate_limited", "stuck_180s"]):
        chosen_idx, model_name, model_cfg, _, configured = select_next_model(cfg["models"], banned, mock_models, idx)
        assert "xing4.1-preview" not in [m.lower() for m in configured], "Banned model leaked!"
        pat, _ = detect_failure_pattern({"goal": "open settings", "events": [{"type": "TOOL_FAILED", "summary": sim_err}]})
        next_idx = (chosen_idx + 1) % len(cfg["models"])
        rotation_trace.append({
            "attempt": step_idx + 1,
            "current_model": model_name,
            "simulated_fault": sim_err,
            "detected_pattern": pat or ("stuck_180s" if sim_err == "stuck_180s" else None),
            "next_model": cfg["models"][next_idx],
        })
        idx = next_idx

    # Verify pluggable Task Profile regex rules (hard_stop_patterns, sleep_patterns, allowed_approval_actions)
    sample_profile = {
        "name": "self_test_profile",
        "goal": "Generic system check",
        "mode": "single_shot",
        "cooldown_seconds": 90,
        "sleep_seconds": 1800,
        "allowed_approval_actions": ["profile_benign_tap"],
        "sleep_patterns": ["每日上限|quota.?exceeded"],
        "hard_stop_patterns": ["人机验证|captcha|账号异常"],
    }
    test_cfg = apply_profile_dict(copy.deepcopy(cfg), sample_profile)
    p_hard_pat, p_hard_hit = match_regex_patterns("页面提示触发人机验证，请人工处理", test_cfg["hard_stop_patterns"])
    p_sleep_pat, p_sleep_hit = match_regex_patterns("今日已达每日上限，请明天再试", test_cfg["sleep_patterns"])
    p_allow_dec, p_allow_rule = evaluate_safety_gate(
        {"status": "awaiting_human", "wake_detail": "确认常规界面弹窗", "pending_approval": {"pending_id": "p9", "run_id": "r1", "action_digest": "3" * 64, "reason": "CUSTOM", "action_type": "profile_benign_tap", "approve_original": True}},
        test_cfg["safety_gate"],
    )
    p_deny_dec, p_deny_rule = evaluate_safety_gate(
        {"status": "awaiting_human", "wake_detail": "确认支付 99 元", "pending_approval": {"pending_id": "p10", "run_id": "r1", "action_digest": "4" * 64, "reason": "CUSTOM", "action_type": "profile_benign_tap", "approve_original": True}},
        test_cfg["safety_gate"],
    )
    profile_checks = {
        "hard_stop_ok": bool(p_hard_pat and p_hard_hit == "人机验证"),
        "sleep_ok": bool(p_sleep_pat and p_sleep_hit == "每日上限"),
        "profile_whitelist_allow_ok": p_allow_dec == "approve",
        "profile_sensitive_override_blocked_ok": p_deny_dec == "reject",
        "details": {
            "hard_stop_hit": p_hard_hit,
            "sleep_hit": p_sleep_hit,
            "whitelist_rule": p_allow_rule,
            "sensitive_override_rule": p_deny_rule,
        },
    }

    all_ok = all(r["ok"] for r in safety_results) and all(
        profile_checks[k] for k in ("hard_stop_ok", "sleep_ok", "profile_whitelist_allow_ok", "profile_sensitive_override_blocked_ok")
    )
    result = {
        "all_ok": all_ok,
        "models": cfg["models"],
        "banned_models": sorted(banned),
        "safety_gate_cases": safety_results,
        "rotation_trace": rotation_trace,
        "profile_checks": profile_checks,
    }
    logger.emit("self_verification_result", **result)
    return 0 if all_ok else 1


class NoCloudRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def run_cloud_profile(cfg, logger):
    """Dispatch at most one named cloud task and observe receipts. Human control stays on the phone."""
    endpoint = "https://mika-relay.tail049c43.ts.net"
    workflow = cfg.get("cloud_workflow_id", "")
    device = cfg.get("cloud_device_id", "")
    if cfg.get("mode") != "single_shot" or not all(
        isinstance(value, str) and re.fullmatch(r"[a-zA-Z0-9_-]{1,80}", value) for value in (workflow, device)
    ):
        logger.emit("cloud_profile_invalid")
        return 1
    try:
        with open(cfg.get("cloud_owner_file", "/opt/mika-relay/data/owner-key"), encoding="utf-8") as stream:
            owner = stream.read().strip()
    except OSError:
        logger.emit("cloud_owner_unavailable")
        return 1
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoCloudRedirect())

    def request(path, data=None):
        payload = json.dumps(data).encode() if data is not None else None
        headers = {"Authorization": f"Bearer {owner}", "Accept": "application/json"}
        if payload is not None:
            headers["Content-Type"] = "application/json"
        try:
            with opener.open(urllib.request.Request(endpoint + path, payload, headers), timeout=12) as reply:
                return reply.status, json.load(reply)
        except urllib.error.HTTPError as error:
            with error:
                try:
                    return error.code, json.load(error)
                except ValueError:
                    return error.code, {}
        except (OSError, ValueError):
            return 0, {}

    request_id = "watchdog-" + uuid.uuid4().hex
    status, reply = request("/api/v1/tasks/dispatch", {
        "workflow_id": workflow, "device_id": device, "request_id": request_id,
    })
    task = reply.get("task_id")
    error = reply.get("error")
    logger.emit("cloud_profile_dispatched", http_status=status, request_id=request_id, task_id=task,
                error_code=error.get("code") if isinstance(error, dict) else None)
    if status not in (200, 201) or not isinstance(task, str) or not re.fullmatch(r"[a-zA-Z0-9_-]{1,80}", task):
        return 1
    cutoff = time.monotonic() + min(1800, max(15, int(cfg.get("cloud_timeout_seconds", 300))))
    previous = None
    while not _STOP_REQUESTED and time.monotonic() < cutoff:
        status, reply = request("/api/v1/tasks/status?" + urllib.parse.urlencode({"task_id": task}))
        current = reply.get("status")
        if status == 200 and current != previous:
            logger.emit("cloud_profile_task_state", task_id=task, status=current)
            previous = current
        if current == "VERIFIED_DONE":
            return 0
        if current == "PAUSED_FOR_HUMAN":
            return 2
        if current in ("PARTIAL_DONE", "FALSE_DONE", "FAILED", "OUT_OF_SCOPE"):
            return 1
        sleep_interruptible(min(10, max(2, int(cfg["poll_seconds"]))))
    logger.emit("cloud_profile_watch_ended", task_id=task, status=previous)
    return 1


def main():
    parser = argparse.ArgumentParser(description="Universal autonomous phone-agent watchdog")
    parser.add_argument("--config", default=DEFAULT_CONFIG_PATH, help="Path to JSON config file")
    parser.add_argument("--profile", default=None, help="Path to pluggable task profile JSON file")
    parser.add_argument("--goal", default=None, help="Arbitrary natural-language instruction")
    parser.add_argument("--mode", choices=["idle", "single_shot", "continuous"], default=None)
    parser.add_argument("--auth-mode", choices=["auto", "bearer", "cookie"], default=None)
    parser.add_argument("--poll-seconds", type=int, default=None)
    parser.add_argument("--stuck-seconds", type=int, default=None)
    parser.add_argument("--cooldown-seconds", type=int, default=None)
    parser.add_argument("--failure-cooldown-seconds", type=int, default=None)
    parser.add_argument("--max-attempts", type=int, default=None)
    parser.add_argument("--token-file", default=None)
    parser.add_argument("--log-file", default=None)
    parser.add_argument("--state-file", default=None)
    parser.add_argument("--verify-rules", action="store_true", help="Run deterministic safety-gate & rotation self-test and exit")
    parser.add_argument("--diagnostics", action="store_true", help="Fetch read-only client diagnostics (/api/v1/control/diagnostics) and exit")
    parser.add_argument("--diagnostics-limit", type=int, default=20, help="Max entries per diagnostics list (default 20)")
    args = parser.parse_args()

    signal.signal(signal.SIGTERM, _handle_signal)
    signal.signal(signal.SIGINT, _handle_signal)

    cfg = load_config(args.config, args)
    logger = Logger(cfg["log_file"])

    if args.verify_rules:
        return run_self_verification(cfg, logger)

    if not args.diagnostics and cfg.get("cloud_workflow_id"):
        return run_cloud_profile(cfg, logger)

    relay = RelayClient(
        base=cfg["relay_base"],
        host=cfg["relay_host"],
        token_file=cfg["token_file"],
        auth_mode=cfg["auth_mode"],
        logger=logger,
    )

    if args.diagnostics:
        dstatus, ddata = relay.diagnostics(limit=args.diagnostics_limit)
        print(json.dumps({"status": dstatus, "diagnostics": ddata}, ensure_ascii=False, indent=2), flush=True)
        return 0 if dstatus == 200 else 1

    state_file = cfg["state_file"]
    state = load_state(state_file)
    state.setdefault("model_index", 0)
    state.setdefault("task_id", None)
    state.setdefault("active_model", None)
    state.setdefault("active_model_config_id", None)
    state.setdefault("signature", None)
    state.setdefault("signature_since", None)
    state.setdefault("offline_count", 0)
    state.setdefault("last_phone_heartbeat_at", None)
    state.setdefault("heartbeat_miss_count", 0)
    state.setdefault("empty_ui_count", 0)
    state.setdefault("accessibility_fail_count", 0)
    if cfg["mode"] == "single_shot":
        # Fresh task tracking for single_shot run (via CLI or profile)
        state["task_id"] = None
        state["active_model"] = None
        state["active_model_config_id"] = None
        state["signature"] = None
        state["signature_since"] = None
    save_state(state_file, state)

    logger.emit(
        "watchdog_started",
        mode=cfg["mode"],
        profile=cfg.get("profile_name"),
        auth_mode=cfg["auth_mode"],
        models=cfg["models"],
        role_models={
            "planner_model": cfg.get("planner_model"),
            "fast_model": cfg.get("fast_model"),
            "vision_model": cfg.get("vision_model"),
        },
        banned_models=cfg["banned_models"],
        poll_seconds=cfg["poll_seconds"],
        stuck_seconds=cfg["stuck_seconds"],
        failure_cooldown_seconds=cfg["failure_cooldown_seconds"],
        completion_cooldown_seconds=cfg["completion_cooldown_seconds"],
        has_goal=bool((cfg.get("goal") or "").strip()),
    )

    single_shot_attempts = 0
    banned_set = set(cfg["banned_models"])

    while not _STOP_REQUESTED:
        try:
            # Reload config dynamically in daemon mode (when not overridden by CLI)
            if args.goal is None and args.mode is None and args.config and os.path.isfile(args.config):
                try:
                    cfg = load_config(args.config, args)
                    banned_set = set(cfg["banned_models"])
                except Exception as exc:
                    logger.emit("config_reload_failed", error=repr(exc))

            status, overview = relay.overview(since_seq=0)
            healthy, health_reason = check_health(status, overview)
            if not healthy:
                state["offline_count"] = int(state.get("offline_count") or 0) + 1
                save_state(state_file, state)
                logger.emit(
                    "health_check_failed",
                    reason=health_reason,
                    auth_mode=relay.active_auth_mode,
                    count=state["offline_count"],
                    status=status,
                    response=overview,
                )
                if state["offline_count"] >= int(cfg["offline_threshold"]):
                    wait_s = int(cfg["offline_cooldown_seconds"])
                    logger.emit("offline_cooldown", seconds=wait_s)
                    state["offline_count"] = 0
                    save_state(state_file, state)
                    sleep_interruptible(wait_s)
                else:
                    sleep_interruptible(cfg["poll_seconds"])
                continue

            state["offline_count"] = 0
            state = update_phone_heartbeat(state, overview)
            state, acc_alert = update_accessibility_watch(
                state,
                overview,
                empty_threshold=int(cfg.get("empty_ui_threshold") or 3),
                fail_threshold=int(cfg.get("accessibility_fail_threshold") or 3),
            )
            if acc_alert:
                alert_file = cfg.get("alert_file") or DEFAULT_ALERT_FILE
                write_local_alert(alert_file, acc_alert)
                logger.emit("accessibility_alert", **acc_alert)
                pause_cloud_dispatch(cfg, logger, reason=str(acc_alert.get("kind") or "accessibility_alert"))
            if heartbeat_stale(state, int(cfg.get("heartbeat_stale_seconds") or 120)):
                logger.emit(
                    "phone_heartbeat_stale",
                    last_phone_heartbeat_at=state.get("last_phone_heartbeat_at"),
                    stale_seconds=int(cfg.get("heartbeat_stale_seconds") or 120),
                )
                pause_cloud_dispatch(cfg, logger, reason="phone_heartbeat_stale")
            running = overview.get("running") or []
            logger.emit(
                "health_check_ok",
                status=status,
                auth_mode=relay.active_auth_mode,
                phone_connected=overview.get("phone_connected"),
                global_paused=overview.get("global_paused"),
                server_version=overview.get("server_version"),
                running_count=len(running),
                last_phone_heartbeat_at=state.get("last_phone_heartbeat_at"),
                empty_ui_count=state.get("empty_ui_count"),
                accessibility_fail_count=state.get("accessibility_fail_count"),
            )

            task_id = state.get("task_id")

            # 1. Monitor active tracked task (or safety-gate any running task in idle/daemon mode)
            if task_id:
                tstatus, task = relay.get_task(task_id, since_seq=0)
                if tstatus != 200 or not isinstance(task, dict):
                    logger.emit(
                        "task_read_failed",
                        task_id=task_id,
                        model=state.get("active_model"),
                        status=tstatus,
                        response=task,
                    )
                    if tstatus == 404:
                        state["task_id"] = None
                        state["active_model"] = None
                        state["signature"] = None
                        state["signature_since"] = None
                    save_state(state_file, state)
                    sleep_interruptible(cfg["poll_seconds"])
                    continue

                task_status = str(task.get("status") or "").lower()
                step = task.get("current_step")
                state_ver = task.get("state_version")
                activity = task.get("current_activity")
                logger.emit(
                    "task_poll",
                    task_id=task_id,
                    model=state.get("active_model"),
                    model_config_id=state.get("active_model_config_id"),
                    status=task_status,
                    step=step,
                    state_version=state_ver,
                    activity=activity,
                    wake_reason=task.get("wake_reason"),
                )

                # 1a. Foundation-level AWAITING_HUMAN safety gate
                if is_awaiting_human(task):
                    decision, matched_rule = evaluate_safety_gate(task, cfg.get("safety_gate"))
                    pending = task.get("pending_approval")
                    api_status, api_resp = None, None
                    if isinstance(pending, dict) and pending.get("pending_id") and pending.get("run_id") and pending.get("action_digest"):
                        wire_decision = "continue" if decision == "approve" else "cancel"
                        api_status, api_resp = relay.decide_approval(
                            task_id,
                            pending["pending_id"],
                            pending["run_id"],
                            pending["action_digest"],
                            wire_decision,
                        )
                    elif decision == "reject":
                        api_status, api_resp = relay.cancel_task(task_id)
                    logger.emit(
                        "safety_gate_decision",
                        task_id=task_id,
                        model=state.get("active_model"),
                        decision=decision,
                        matched_rule=matched_rule,
                        pending_approval=pending,
                        api_status=api_status,
                        api_response=api_resp,
                    )
                    if decision == "reject":
                        # Ensure rejected sensitive task does not linger
                        if api_status not in (200, 201, 202):
                            relay.cancel_task(task_id)
                        fetch_and_log_diagnostics(relay, logger, task_id, trigger="safety_gate_reject")
                        state["task_id"] = None
                        state["active_model"] = None
                        state["signature"] = None
                        state["signature_since"] = None
                        save_state(state_file, state)
                        if cfg["mode"] == "single_shot":
                            logger.emit("single_shot_stopped_by_safety_gate", task_id=task_id, rule=matched_rule)
                            return 2
                    save_state(state_file, state)
                    sleep_interruptible(cfg["poll_seconds"])
                    continue

                # 1a-2. Profile hard_stop_patterns (e.g. CAPTCHA / account anomaly -> never bypass, halt immediately)
                outcome_text = extract_task_outcome_text(task)
                hard_pat, hard_hit = match_regex_patterns(outcome_text, cfg.get("hard_stop_patterns"))
                if hard_pat:
                    if task_status not in FAIL_STATUSES and task_status not in DONE_STATUSES:
                        relay.cancel_task(task_id)
                    alert = {
                        "ts": now_text(),
                        "task_id": task_id,
                        "profile": cfg.get("profile_name"),
                        "pattern": hard_pat,
                        "matched": hard_hit,
                        "status": task_status,
                        "step": step,
                    }
                    try:
                        alert_file = cfg.get("alert_file") or DEFAULT_ALERT_FILE
                        os.makedirs(os.path.dirname(alert_file), exist_ok=True)
                        with open(alert_file, "a", encoding="utf-8") as af:
                            af.write(json.dumps(alert, ensure_ascii=False) + "\n")
                    except OSError:
                        pass
                    logger.emit("profile_hard_stop_triggered", **alert)
                    fetch_and_log_diagnostics(relay, logger, task_id, trigger="profile_hard_stop")
                    state["task_id"] = None
                    state["active_model"] = None
                    state["signature"] = None
                    state["signature_since"] = None
                    save_state(state_file, state)
                    return 2

                # 1a-3. Profile sleep_patterns (e.g. quota/rate cap -> cancel & sleep)
                sleep_pat, sleep_hit = match_regex_patterns(outcome_text, cfg.get("sleep_patterns"))
                if sleep_pat:
                    if task_status not in FAIL_STATUSES and task_status not in DONE_STATUSES:
                        relay.cancel_task(task_id)
                    wait_s = compute_sleep_duration(cfg)
                    logger.emit(
                        "profile_sleep_triggered",
                        task_id=task_id,
                        profile=cfg.get("profile_name"),
                        pattern=sleep_pat,
                        matched=sleep_hit,
                        sleep_seconds=wait_s,
                        sleep_until_hour=cfg.get("sleep_until_hour"),
                    )
                    fetch_and_log_diagnostics(relay, logger, task_id, trigger="profile_sleep")
                    state["task_id"] = None
                    state["active_model"] = None
                    state["signature"] = None
                    state["signature_since"] = None
                    save_state(state_file, state)
                    if cfg["mode"] == "single_shot":
                        return 3
                    sleep_interruptible(wait_s)
                    continue

                # 1b. Deterministic fault takeover check
                fail_pattern, raw_err = detect_failure_pattern(task)
                terminal_fail = task_status in FAIL_STATUSES
                sig = task_progress_signature(task)
                now_ts = time.time()
                if state.get("signature") != sig:
                    state["signature"] = sig
                    state["signature_since"] = now_ts
                stuck_elapsed = now_ts - float(state.get("signature_since") or now_ts)
                stuck = (task_status == "running") and (stuck_elapsed > float(cfg["stuck_seconds"]))

                if fail_pattern or terminal_fail or stuck:
                    reason = fail_pattern or (f"stuck_{int(stuck_elapsed)}s" if stuck else task_status)
                    if task_status not in FAIL_STATUSES:
                        cstatus, cresp = relay.cancel_task(task_id)
                    else:
                        cstatus, cresp = None, {"skipped": f"already_{task_status}"}

                    old_index = int(state.get("model_index") or 0) % len(cfg["models"])
                    next_index = (old_index + 1) % len(cfg["models"])
                    old_model = state.get("active_model") or cfg["models"][old_index]
                    next_model = cfg["models"][next_index]
                    state["model_index"] = next_index
                    state["task_id"] = None
                    state["active_model"] = None
                    state["active_model_config_id"] = None
                    state["signature"] = None
                    state["signature_since"] = None
                    save_state(state_file, state)

                    logger.emit(
                        "task_failed_rotate_model",
                        task_id=task_id,
                        reason=reason,
                        status=task_status,
                        step=step,
                        raw_error=raw_err,
                        cancel_status=cstatus,
                        cancel_response=cresp,
                        old_model=old_model,
                        next_model=next_model,
                        cooldown_seconds=cfg["failure_cooldown_seconds"],
                    )
                    fetch_and_log_diagnostics(relay, logger, task_id, trigger="task_failed")
                    if cfg["mode"] == "single_shot" and single_shot_attempts >= int(cfg["max_single_shot_attempts"]):
                        logger.emit("single_shot_exhausted", attempts=single_shot_attempts)
                        return 1
                    sleep_interruptible(cfg["failure_cooldown_seconds"])
                    continue

                # 1c. Completion check
                if task_status in DONE_STATUSES:
                    logger.emit(
                        "task_completed",
                        task_id=task_id,
                        model=state.get("active_model"),
                        model_config_id=state.get("active_model_config_id"),
                        step=step,
                        outcome=str(task.get("outcome") or task.get("current_activity") or "")[:600],
                        mode=cfg["mode"],
                    )
                    fetch_and_log_diagnostics(relay, logger, task_id, trigger="task_completed")
                    state["task_id"] = None
                    state["active_model"] = None
                    state["active_model_config_id"] = None
                    state["signature"] = None
                    state["signature_since"] = None
                    save_state(state_file, state)
                    if cfg["mode"] == "single_shot":
                        return 0
                    sleep_interruptible(cfg["completion_cooldown_seconds"])
                    continue

                save_state(state_file, state)
                sleep_interruptible(cfg["poll_seconds"])
                continue

            # 2. Anti-concurrency: never dispatch if another task is already running
            if running:
                for rt in running:
                    rt_id = rt.get("task_id")
                    if rt_id and is_awaiting_human(rt):
                        # Inspect full task detail to enforce safety gate even on externally started tasks
                        tstatus, full_rt = relay.get_task(rt_id, since_seq=0)
                        if tstatus == 200 and isinstance(full_rt, dict) and is_awaiting_human(full_rt):
                            decision, matched_rule = evaluate_safety_gate(full_rt, cfg.get("safety_gate"))
                            pending = full_rt.get("pending_approval")
                            api_status, api_resp = None, None
                            if decision == "reject":
                                if isinstance(pending, dict) and pending.get("pending_id"):
                                    api_status, api_resp = relay.decide_approval(
                                        rt_id, pending["pending_id"], pending["run_id"], pending["action_digest"], "cancel"
                                    )
                                else:
                                    api_status, api_resp = relay.cancel_task(rt_id)
                            logger.emit(
                                "external_task_safety_gate",
                                task_id=rt_id,
                                decision=decision,
                                matched_rule=matched_rule,
                                api_status=api_status,
                                api_response=api_resp,
                            )
                logger.emit(
                    "waiting_running_task",
                    running=[
                        {"task_id": t.get("task_id"), "status": t.get("status"), "step": t.get("current_step")}
                        for t in running
                    ],
                )
                save_state(state_file, state)
                sleep_interruptible(cfg["poll_seconds"])
                continue

            # 3. Idle mode or empty goal: stay alive as healthy daemon without dispatching
            goal = (cfg.get("goal") or "").strip()
            if cfg["mode"] == "idle" or not goal:
                save_state(state_file, state)
                sleep_interruptible(cfg["poll_seconds"])
                continue

            # 4. Select next available non-blacklisted model from rotation pool
            start_index = int(state.get("model_index") or 0) % len(cfg["models"])
            chosen_index, model_name, chosen_cfg, unavailable, configured = select_next_model(
                cfg["models"], banned_set, overview.get("models") or [], start_index
            )
            if chosen_index is None:
                logger.emit(
                    "no_pool_model_configured",
                    unavailable=unavailable,
                    configured_models=configured,
                )
                save_state(state_file, state)
                if cfg["mode"] == "single_shot":
                    return 1
                sleep_interruptible(cfg["poll_seconds"])
                continue

            state["model_index"] = chosen_index
            request_id = "watchdog-" + datetime.now(TZ).strftime("%Y%m%d%H%M%S")
            cstatus, cresp = relay.create_task(
                goal=goal,
                model_config_id=chosen_cfg.get("config_id"),
                request_id=request_id,
                conversation_id=None,
                task_type=cfg.get("task_type"),
            )
            new_task = cresp.get("task_id") if isinstance(cresp, dict) else None
            logger.emit(
                "task_create_result",
                status=cstatus,
                task_id=new_task,
                model=model_name,
                model_config_id=chosen_cfg.get("config_id"),
                mode=cfg["mode"],
                request_id=request_id,
                unavailable_before=unavailable,
                response=cresp,
            )
            if cstatus in (200, 201) and new_task:
                single_shot_attempts += 1
                state["task_id"] = new_task
                state["active_model"] = model_name
                state["active_model_config_id"] = chosen_cfg.get("config_id")
                state["signature"] = None
                state["signature_since"] = time.time()
            else:
                # Rotate on create failure (e.g. model rejected) and apply failure cooldown
                state["model_index"] = (chosen_index + 1) % len(cfg["models"])
                save_state(state_file, state)
                if cfg["mode"] == "single_shot":
                    single_shot_attempts += 1
                    if single_shot_attempts >= int(cfg["max_single_shot_attempts"]):
                        return 1
                sleep_interruptible(cfg["failure_cooldown_seconds"])
                continue

            save_state(state_file, state)
            sleep_interruptible(cfg["poll_seconds"])
        except KeyboardInterrupt:
            logger.emit("watchdog_stopped", reason="keyboard_interrupt")
            return 0
        except Exception as exc:
            logger.emit("watchdog_exception", error=repr(exc))
            sleep_interruptible(cfg["poll_seconds"])

    logger.emit("watchdog_stopped", reason="signal")
    return 0


if __name__ == "__main__":
    sys.exit(main())
