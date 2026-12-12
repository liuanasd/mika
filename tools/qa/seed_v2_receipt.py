#!/usr/bin/env python3
"""Cross-check the first seed-v2 receipt. Offline, no production dependencies.

Only the two aggregate files from this reviewed release and optionally a fresh
seedctl status JSON from its first import. Never feed raw annotations to this
command. This is an accounting check, not permission to publish or a device QA.
"""

import argparse
import hashlib
import json
from pathlib import Path
import re
import sys


# Independent byte pins, not hashes supplied by a bundle or downloaded at run time.
# Future releases need a new reviewed receipt; do not overwrite this audit.
REPORT_PIN = "3ed6311e8261b31063ecb169e5161ef1abb5688eb59365354b191fe2e9a43ae7"
BUNDLE_PIN = "5b61ddea8d0ec9aa7e1b41a38e0ff45d7ef478a5e520d7c3fb539a0418c2d074"
INPUT_PIN = "beb91ae4c7bea47c563848acc251f09f76df1fe1cfcc6ae8b396a5b702ec5345"
SCOPE = "external_public_review"


def check(value, code):
    if not value:
        raise ValueError(code)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def fields(items):
    obj = dict(items)
    check(len(obj) == len(items), "duplicate key")
    return obj


def load(path, pin=None):
    check(path.is_file() and not path.is_symlink(), "not a regular file")
    with path.open("rb") as file:
        data = file.read(16385)
    check(0 < len(data) <= 16384, "size mismatch")
    check(pin is None or digest(data) == pin, "release mismatch")
    return json.loads(data.decode("utf-8"), object_pairs_hook=fields), len(data)


def inspect_local(directory):
    report, _ = load(directory / "report.json", REPORT_PIN)
    bundle, n = load(directory / "seed-v2.json", BUNDLE_PIN)
    check(report["schema"] == "mika.seed.local_report.v2"
          and report["status"] == "CANDIDATE_ONLY"
          and report["pack_bytes"] == n and report["pack_sha256"] == BUNDLE_PIN,
          "report binding")
    check(bundle["schema"] == "mika.seed.v2" and bundle["namespace"] == SCOPE
          and bundle["state"] == "candidate" and bundle["published"] == report["published"] == 0
          and len(bundle["sources"]) == 1, "not candidate-only")
    src = bundle["sources"][0]
    check(src["source"] == report["source"] == "gui_odyssey"
          and src["sha256"] == report["pins_sha256"] == INPUT_PIN
          and len(report["policy"]) == 9
          and [k for k, v in report["policy"].items() if not v.startswith("BLOCK_")] == [src["source"]],
          "source binding")

    s = report["stats"]
    check(s["source_index_rows"] == s["held_out_union"] + s["train_intersection"]
          and s["train_intersection"] == (s["held_out_app_or_task"] + s["near_holdout"]
                                           + s["initial_risk_or_category"] + s["inspected_rows"])
          and s["inspected_rows"] == s["private_or_sensitive_context"] + s["duplicates"] + s["accepted_rows"]
          and s["accepted_rows"] == s["complete_rows"] + s["incomplete_rows"] == src["accepted_rows"],
          "denominator mismatch")

    cv = report["cross_validation"]
    counts = {x["category"]: x["support_rows"] for x in src["concepts"]}
    check(cv["rows"] == s["accepted_rows"] and 3 <= cv["app_groups"] <= cv["rows"]
          and len(counts) == len(src["concepts"]) == 6
          and counts["evaluation"] == cv["rows"] and counts["recovery"] == s["incomplete_rows"]
          and all(2 <= v <= s["complete_rows"] for k, v in counts.items()
                  if k not in {"evaluation", "recovery"})
          and cv["smoothed_support"] == {k: round((v + 1) / (cv["rows"] + 2), 6)
                                        for k, v in counts.items()}, "inconsistent support")
    return src, s, counts


def inspect_status(path, src, version):
    # A saved status is neither an authenticated connection nor proof of runtime use.
    status, _ = load(path)
    empty = digest(b'{"schema":"mika.seed.publications.v2","epoch":0,"published":[]}' + b"\n")
    check(status["namespace"] == SCOPE and status["operation"] == "status"
          and status["changed"] is False and type(status["active"]) is int
          and status["active"] == 0 and type(status["events"]) is int and status["events"] == 1
          and status["published_sha256"] == empty
          and re.fullmatch("[0-9a-f]{64}", status["registry_sha256"])
          and status["registry_sha256"] != "0" * 64, "not an empty initial publication")
    expected = [{"id": version, "source": src, "import_sha256": BUNDLE_PIN, "state": "candidate"}]
    check(json.dumps(status["versions"], sort_keys=True) == json.dumps(expected, sort_keys=True),
          "not the reviewed candidate")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, help="first local cold-start output directory")
    parser.add_argument("--cloud-status", type=Path, help="fresh, separate seedctl status JSON")
    args = parser.parse_args()
    try:
        src, stats, counts = inspect_local(args.directory)
        version = digest("\0".join((SCOPE, src["source"], INPUT_PIN)).encode("ascii"))
        if args.cloud_status is not None:
            inspect_status(args.cloud_status, src, version)
    except (KeyError, ValueError, OSError, TypeError, AttributeError, RecursionError, IndexError):
        print("Receipt unavailable or inconsistent. Stop; do not publish.", file=sys.stderr)
        return 1
    print(json.dumps({
        "local_receipt": "CONSISTENT", "bundle_sha256": BUNDLE_PIN, "expected_version": version,
        "accepted_rows": stats["accepted_rows"], "accepted_steps": stats["accepted_steps"],
        "support": counts, "status_receipt": "CONSISTENT" if args.cloud_status else "NOT_SUPPLIED",
        "device": "NOT_RUN", "retrieval_impact": "NOT_RUN", "weight_training": "NOT_RUN",
    }, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main())
