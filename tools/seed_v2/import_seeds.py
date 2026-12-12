#!/usr/bin/env python3
"""Offline workstation importer: public-source observations -> inert concept counts.

Python >=3.10, standard library only. No Relay, device, model or private DB access.
Only metadata at a reviewed revision is fetched. The source tree is not executed.
"""

import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
import hashlib
import json
from pathlib import Path
import re
import sys
import time
import unicodedata
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

POLICY = {
    "ui_genie_agent_16k": "BLOCK_MIXED_EVALUATION_LINEAGE",
    "ui_genie_rm_517k": "BLOCK_MIXED_EVALUATION_LINEAGE",
    "uni_gui_openmobile": "BLOCK_ANDROIDWORLD_LINEAGE",
    "droidtask": "BLOCK_EVALUATION_AND_DATA_LICENSE",
    "gui_odyssey": "PINNED_TRAIN_INTERSECTION_ONLY",
    "openmobile_data_v2": "BLOCK_DATA_LICENSE",
    "androidcontrol": "BLOCK_EVALUATION_LINEAGE",
    "android_in_the_wild": "BLOCK_PENDING_SPLIT_AND_OVERLAP_REVIEW",
    "aguvis_stage2": "BLOCK_MIXED_EVALUATION_LINEAGE",
}
KEYS = {
    "evaluation": "verify_outcome",
    "exploration": "inspect_unseen_state",
    "operation": "ground_before_action",
    "perception": "distinguish_controls",
    "planning": "replan_from_observation",
    "recovery": "check_before_retry",
}
PIN_SHA = "beb91ae4c7bea47c563848acc251f09f76df1fe1cfcc6ae8b396a5b702ec5345"
SPLITS = ("app", "device", "random", "task")
TRAIN_DIGEST = "5ede1b76b835d4268c99955c65b3ebd849b51a84d24656abfd4d3487f76ed50c"
HOLDOUT_DIGEST = "0ddf4862079cef5c7a3714e27909429062263ac75c7e940fd612f1cee2aa3b3d"
LOW_RISK = ("General_Tool", "Information_Management")
# This is a narrow training-source filter, never a runtime authorization rule.
# Source-specific substrings are deliberately conservative on task metadata.
EXCLUDE = re.compile(
    r"account|transac|lock|bank|\bpin\b|password|pay|send|share|financ|sign in|loan|"
    r"money|purchase|log in|email|@|[0-9]{3}|social|https?|security|wallet|credit|"
    r"invoice|authentic|license|contact|verifi|currency|sign up|code|identif|"
    r"\bcall\b|buy|recipient|chat|message", re.I)
# All descriptive text is discarded, including snippets that pass this detector.
# Detect concrete identifiers and high-risk controls even in on-screen context.
SENSITIVE = re.compile(
    r"@|https?://|www\.|(?:\d[ .()+-]?){7,}|(?:[a-f0-9]{32,})|[A-Za-z0-9_/-]{36,}|"
    r"\b(?:password|passcode|passphrase|otp|pin|credential|token|secret|captcha|"
    r"banking|bank|wallet|payment|transaction|checkout|routing number|credit card|"
    r"debit card|private key|seed phrase|api key|recovery phrase|authenticator|"
    r"verification code|phone number|e-?mail address|sign[ -]?in|log[ -]?in|"
    r"social security|biometric|fingerprint|two.factor)\b|"
    r"密码|口令|验证码|私钥|银行卡|支付|转账|身份证|手机号|助记词|人脸识别|指纹", re.I)


class Refused(Exception):
    pass


def require(condition, code):
    if not condition:
        raise Refused(code)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def encode(obj):
    return (json.dumps(obj, allow_nan=False, separators=(",", ":")) + "\n").encode("ascii")


def no_duplicates(items):
    obj = dict(items)
    require(len(obj) == len(items), "duplicate_field")
    return obj


def strict_load(data):
    def reject(_):
        raise Refused("invalid_json_number")
    return json.loads(data.decode("utf-8"), object_pairs_hook=no_duplicates, parse_constant=reject)


class SafeRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        dst = urlsplit(newurl)
        require(dst.scheme == "https" and dst.netloc == "huggingface.co", "unexpected_origin")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def fetch(lock, name, spec):
    # No credentials, remote code, compressed data or user-supplied URL.
    root = "https://huggingface.co/datasets/{repository}/resolve/{revision}/".format(**lock)
    limit = spec["bytes"]
    require(0 < limit <= 3_000_000, "source_size")
    for attempt in range(3):
        try:
            with build_opener(SafeRedirect).open(
                Request(root + name, headers={"Accept-Encoding": "identity"}), timeout=25
            ) as resp:
                require(resp.status == 200, "source_status")
                data = resp.read(limit + 1)
            break
        except OSError:
            if attempt == 2:
                raise Refused("download_failed") from None
            time.sleep(2 ** attempt)
    require(len(data) == limit and sha(data) == spec["sha256"], "source_integrity")
    if "git_blob" in spec:
        blob = b"blob %d\0" % limit + data
        require(hashlib.sha1(blob, usedforsecurity=False).hexdigest() == spec["git_blob"],
                "git_blob_mismatch")
    return data


def read_lock():
    data = Path(__file__).with_name("gui_odyssey.pins.json").read_bytes()
    require(sha(data) == PIN_SHA, "unapproved_source_manifest")
    lock = strict_load(data)
    require(lock["schema"] == "mika.seed.pins.v2" and lock["source"] == "gui_odyssey"
            and lock["license"] == "CC-BY-4.0" and len(lock["sample_pins"]) == 31,
            "manifest")
    return lock


def names_digest(names):
    return sha("".join(name + "\n" for name in sorted(names)).encode("ascii"))


def split_boundary(lock):
    """Validation: no annotations are ever requested for the four test sets."""
    card = fetch(lock, "README.md", lock["files"]["README.md"])
    require(b"\nlicense: cc-by-4.0\n" in card and b"creativecommons.org/licenses/by/4.0/" in card,
            "license_unverified")
    intersection = None
    forbidden = set()
    population = None
    for key in SPLITS:
        path = f"splits/{key}_split.json"
        labels = strict_load(fetch(lock, path, lock["files"][path]))
        require(set(labels) == {"train", "test"}, "unexpected_split")
        a, b = set(labels["train"]), set(labels["test"])
        require(len(a) == len(labels["train"]) and len(b) == len(labels["test"])
                and a and b and a.isdisjoint(b), "dirty_split")
        require(population is None or population == a | b, "inconsistent_split")
        population = a | b
        intersection = a if intersection is None else intersection & a
        forbidden |= b
    require(len(population) == 8334 and names_digest(intersection) == TRAIN_DIGEST
            and names_digest(forbidden) == HOLDOUT_DIGEST
            and intersection == population - forbidden, "split_identity")
    return intersection, forbidden


def apps(row):
    return tuple(sorted(re.sub("[^a-z]", "", app.lower()) for app in row["app"]))


def tokens(row):
    text = row["instruction"].casefold()
    for app in sorted(row["app"], key=len, reverse=True):
        text = text.replace(app.casefold(), " APP ")
    return frozenset(re.findall("[a-z]{3,}", text))


def normal(text):
    return unicodedata.normalize("NFKC", text).casefold()


def eligible_ids(lock, stats):
    train, holdout = split_boundary(lock)
    stats.update(train_intersection=len(train), held_out_union=len(holdout))
    rows = strict_load(fetch(lock, "all_annot.json", lock["files"]["all_annot.json"]))
    names = {r["episode_id"] + ".json" for r in rows}
    require(len(rows) == len(names) == 8334 and names == train | holdout
            and all(re.fullmatch(r"[0-9]{16}\.json", n) for n in names), "invalid_index")
    stats["source_index_rows"] = len(rows)
    test_rows = [r for r in rows if r["episode_id"] + ".json" in holdout]
    blocked_apps = {apps(r) for r in test_rows}
    blocked_tasks = {tokens(r) for r in test_rows}
    chosen = []
    for r in rows:
        if r["episode_id"] + ".json" not in train:
            continue
        words = tokens(r)
        if not words or apps(r) in blocked_apps or words in blocked_tasks:
            stats["held_out_app_or_task"] += 1
            continue
        if r["category"] not in LOW_RISK or EXCLUDE.search(str(r["app"]) + " " + r["instruction"]):
            stats["initial_risk_or_category"] += 1
            continue
        score = max(len(words & held) / len(words | held) for held in blocked_tasks)
        if score > 0.60:
            stats["near_holdout"] += 1
            continue
        chosen.append((score, r["episode_id"], r))
    selected = [r for _, _, r in sorted(chosen)]
    digest = sha("".join(r["episode_id"] + "\n" for r in selected).encode("ascii"))
    require(digest == lock["sample_index_sha256"] and len(selected) == len(lock["sample_pins"]),
            "sample_not_reviewed")
    stats["inspected_rows"] = len(selected)
    return selected


@dataclass(frozen=True)
class Observation:
    # Group, task and shape digests are work-memory deduplication keys only.
    group: str
    task: str
    shape: str
    concepts: frozenset
    step_count: int
    quality: int
    incomplete: bool


def private_text(value):
    if isinstance(value, str):
        return bool(SENSITIVE.search(normal(value)))
    if isinstance(value, list):
        return any(private_text(v) for v in value)
    if isinstance(value, dict):
        return any(private_text(v) for v in value.values())
    return False


def valid_target(step, w, h):
    points, box = step["info"], step.get("sam2_bbox")
    if not isinstance(box, list) or len(box) != 4 or not all(type(n) is int for n in box):
        return False
    left, top, right, bottom = box
    if not (0 <= left < right <= w and 0 <= top < bottom <= h):
        return False
    if not isinstance(points, list) or not points or not isinstance(points[0], list):
        return False
    if len(points[0]) != 2 or not all(type(n) is int for n in points[0]):
        return False
    x, y = points[0]
    return left <= x <= right and top <= y <= bottom


def observe(raw, index_row):
    # No instructions, pixels, coordinates, labels or action paths leave this adapter.
    require(raw["episode_id"] == index_row["episode_id"], "misbound_sample")
    task, steps = raw["task_info"], raw["steps"]
    require(all(task[k] == index_row[k] for k in ("instruction", "category", "app")),
            "annotation_index_mismatch")
    require(all(raw["device_info"][k] == index_row[k] for k in ("h", "w")),
            "geometry_mismatch")
    require(2 <= len(steps) == raw["step_length"] == index_row["step_length"] <= 128,
            "length_mismatch")
    require([st["step"] for st in steps] == list(range(len(steps))), "step_gap")
    require(steps[-1]["action"] in {"COMPLETE", "INCOMPLETE"}, "no_terminal")
    if private_text(task) or any(private_text({k: v for k, v in s.items() if k != "screenshot"})
                                 for s in steps):
        return "private_or_sensitive_context"
    w, h = index_row["w"], index_row["h"]
    sequence = []
    targets = set()
    clicks = grounded = complete_context = 0
    for s in steps[:-1]:
        action = s["action"]
        if action not in {"CLICK", "LONG_PRESS", "TEXT", "TYPE", "SCROLL"}:
            return "unexpected_action"
        if action == "CLICK" and isinstance(s["info"], str):
            action = s["info"]
            if action not in {"KEY_HOME", "KEY_BACK", "KEY_APPSELECT", "KEY_ENTER"}:
                return "unexpected_key"
        if action in {"CLICK", "LONG_PRESS"}:
            clicks += 1
            if valid_target(s, w, h):
                targets.add(tuple(s["sam2_bbox"]))
                grounded += 1
        if s.get("description") and s.get("context") and s.get("intention"):
            complete_context += 1
        sequence.append(action)
    if not clicks or not grounded or complete_context < (len(sequence) + 1) // 2:
        return "insufficient_structure"
    quality = round(50 * (grounded / clicks + complete_context / len(sequence)))
    if quality < 75:
        return "low_observability"
    incomplete = steps[-1]["action"] == "INCOMPLETE"
    # Structural proxies for review, not causal labels. Never transfer a failed
    # path as a successful one. The only signals from incomplete annotations
    # are that an outcome can be negative and retries warrant a prior check.
    cues = {"evaluation"}
    if incomplete:
        cues.add("recovery")
    else:
        cues.add("operation")
        if len(targets) >= 2:
            cues.add("perception")
        if "SCROLL" in sequence[:-1]:
            cues.add("exploration")
        if any(v in {"KEY_HOME", "KEY_APPSELECT"} for v in sequence[:-1]):
            cues.add("planning")
    return Observation(
        sha(encode(apps(index_row))), sha(encode(sorted(tokens(index_row)))),
        sha(encode(sequence)), frozenset(cues), len(steps), quality, incomplete)


def learn(rows):
    # Beta(1,1) posterior means, not a phone policy, model weights or success rates.
    support = Counter(c for row in rows for c in row.concepts)
    return {k: (support[k] + 1) / (len(rows) + 2) for k in KEYS}


def evaluate(rows):
    """Held-out app-combination structural fit on public TRAIN rows only."""
    groups = sorted({row.group for row in rows})
    if len(groups) < 3:
        return {"status": "BLOCKED", "reason": "insufficient_distinct_groups"}
    loss = Counter()
    for group in groups:
        priors = learn([row for row in rows if row.group != group])
        for row in rows:
            if row.group == group:
                for k, value in priors.items():
                    loss[k] += (value - int(k in row.concepts)) ** 2
    return {
        "status": "MEASURED_TRAIN_STRUCTURE_ONLY",
        "app_groups": len(groups),
        "rows": len(rows),
        "brier_by_category": {k: round(loss[k] / len(rows), 6) for k in KEYS},
        "smoothed_support": {k: round(v, 6) for k, v in learn(rows).items()},
    }


def extract(lock, stats):
    selected = eligible_ids(lock, stats)
    signals, seen_files, seen_tasks, seen_shapes = [], set(), set(), set()

    def one(entry):
        row, pin = entry
        data = fetch(lock, "annotations/" + row["episode_id"] + ".json", pin)
        return observe(strict_load(data), row)

    # IO only; ordered collection makes repeated fresh imports identical.
    with ThreadPoolExecutor(max_workers=3) as pool:
        pins = lock["sample_pins"]
        for pin, result in zip(pins, pool.map(one, zip(selected, pins))):
            stats["source_annotation_bytes"] += pin["bytes"]
            if isinstance(result, str):
                stats[result] += 1
                continue
            if pin["sha256"] in seen_files or result.task in seen_tasks or result.shape in seen_shapes:
                stats["duplicates"] += 1
                continue
            seen_files.add(pin["sha256"])
            seen_tasks.add(result.task)
            seen_shapes.add(result.shape)
            signals.append(result)
    stats["accepted_rows"] = len(signals)
    stats["accepted_steps"] = sum(s.step_count for s in signals)
    stats["incomplete_rows"] = sum(s.incomplete for s in signals)
    stats["complete_rows"] = len(signals) - stats["incomplete_rows"]
    stats["duplicates"] += 0
    return signals


def pack(lock, rows, metrics):
    # k>=2 supporting groups per concept. No arbitrary free-text channel.
    if len(rows) < 4 or metrics["status"] != "MEASURED_TRAIN_STRUCTURE_ONLY":
        return None
    candidates = []
    for category, key in KEYS.items():
        supporting = [r for r in rows if category in r.concepts]
        if len({r.group for r in supporting}) >= 2:
            candidates.append(dict(category=category, concept=key, support_rows=len(supporting)))
    if not candidates:
        return None
    source = dict(
        source=lock["source"], revision=lock["revision"], license=lock["license"],
        sha256=PIN_SHA, license_verified=True, privacy_checked=True, eval_isolated=True,
        accepted_rows=len(rows), quality=round(sum(r.quality for r in rows) / len(rows)),
        concepts=candidates,
    )
    return encode(dict(schema="mika.seed.v2", namespace="external_public_review",
                       state="candidate", published=0, sources=[source]))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", choices=POLICY, default="gui_odyssey")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--audit-only", action="store_true")
    mode.add_argument("--output-dir", type=Path)
    args = parser.parse_args()
    lock = read_lock()
    if args.audit_only:
        print(encode({"policy": POLICY, "pins_sha256": PIN_SHA,
                      "sample_pins": len(lock["sample_pins"]), "network": False}).decode().strip())
        return 0
    out = args.output_dir
    out.mkdir(mode=0o700, parents=True, exist_ok=True)
    require(out.is_dir() and not out.is_symlink() and not any(out.iterdir()), "output_not_empty")
    stats = Counter()
    report = dict(schema="mika.seed.local_report.v2", source=args.source,
                  policy=POLICY, stats=stats, published=0, device="NOT_RUN",
                  retrieval_impact="NOT_RUN", weight_training="NOT_RUN")
    payload = None
    if args.source != lock["source"]:
        report.update(status="BLOCKED", reason=POLICY[args.source])
    else:
        report["pins_sha256"] = PIN_SHA
        try:
            rows = extract(lock, stats)
            review = evaluate(rows)
            report["cross_validation"] = review
            payload = pack(lock, rows, review)
            if payload:
                report.update(status="CANDIDATE_ONLY", pack_sha256=sha(payload),
                              pack_bytes=len(payload))
            else:
                report.update(status="BLOCKED", reason="insufficient_support")
        except Refused as exc:
            report.update(status="BLOCKED", reason=str(exc))
        except (OSError, ValueError, KeyError, TypeError, IndexError, RecursionError):
            report.update(status="BLOCKED", reason="source_unavailable_or_invalid")
    with (out / "report.json").open("xb") as f:
        f.write(encode(report))
    if payload:
        with (out / "seed-v2.json").open("xb") as f:
            f.write(payload)
    print(encode(report).decode().strip())
    return 0 if payload else 3


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (Refused, OSError, ValueError, KeyError, TypeError, IndexError, RecursionError):
        print("Import blocked: invalid pins or output target.", file=sys.stderr)
        sys.exit(2)
