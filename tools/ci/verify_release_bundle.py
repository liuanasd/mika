"""Final acceptance gate. Historical status inspection is never release approval."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import zipfile

if __package__:
    from .verify_live_relay import check_executable, check_live_report, require, unique_object
else:
    from verify_live_relay import check_executable, check_live_report, require, unique_object

PIN = "be3a31fffe937464a5aa5e65b253a01fa100bb4eb3e002fee343d5a8affc6590"
REQUIRED_KEYS = ("git_sha", "apk_sha256", "apk_signer_sha256", "relay_sha256", "test_results")
REQUIRED_CASES = [f"T{i:02d}" for i in range(1, 34)]


def verify_release_manifest(manifest: dict) -> list[str]:
    """Historical C12 field checks only; these do not authenticate artifacts."""
    if not isinstance(manifest, dict):
        return ["INVALID_MANIFEST"]
    errs = []
    for k in REQUIRED_KEYS:
        if not manifest.get(k):
            errs.append(f"MISSING_{k.upper()}")
        elif k != "test_results" and (not isinstance(manifest[k], str) or
                not re.fullmatch("[0-9a-f]{40}" if k == "git_sha" else "[0-9a-f]{64}", manifest[k])):
            errs.append(f"INVALID_{k.upper()}")
    results = manifest.get("test_results")
    if not isinstance(results, dict):
        return errs + ["INVALID_TEST_RESULTS"]
    for cid in REQUIRED_CASES:
        st = results.get(cid)
        if st != "PASS":
            errs.append(f"CASE_{cid}_NOT_PASS:{st}")
    return errs


def read_report(path):
    with path.open("rb") as f:
        raw = f.read(1_048_577)
    require(len(raw) <= 1_048_576, "REPORT_SIZE")
    obj = json.loads(raw.decode("utf-8"), object_pairs_hook=unique_object)
    require(isinstance(obj, dict), "INVALID_REPORT")
    return obj


def final_status(m, revision):
    require(not verify_release_manifest(m), "INCOMPLETE_MANIFEST")
    require(m.get("release_status") == "FINAL_ACCEPTED" and m.get("manual_qa") == "PASS"
            and not m.get("blocked_reason") and all(x == "PASS" for x in m["test_results"].values()),
            "NOT_FINAL_ACCEPTED")
    require(m["git_sha"] == revision and m["apk_signer_sha256"] == PIN, "REVISION_OR_SIGNER")
    require(type(m.get("apk_versionCode")) is int and 89 <= m["apk_versionCode"] <= 2147483647 and
            isinstance(m.get("apk_versionName"), str) and re.fullmatch(r"[A-Za-z0-9._-]{1,24}", m["apk_versionName"])
            and type(m.get("apk_size")) is int and m["apk_size"] > 0, "APK_METADATA")


def inspect_apk(path, m):
    def digest():
        sha = hashlib.sha256()
        with path.open("rb") as fp:
            for block in iter(lambda: fp.read(1 << 20), b""):
                sha.update(block)
        return sha.hexdigest()

    def output(*args):
        return subprocess.check_output([*args, str(path.resolve())], timeout=120,
                                       text=True, stderr=subprocess.DEVNULL)

    require(path.lstat().st_size == m["apk_size"] and not path.is_symlink() and path.is_file()
            and digest() == m["apk_sha256"], "APK_HASH_OR_SIZE")
    certs = re.findall(r"^Signer #\d+ certificate SHA-256 digest:\s*([0-9a-fA-F]{64})\s*$",
                       output("apksigner", "verify", "--print-certs"), re.M)
    require(len(certs) == 1 and certs[0].lower() == PIN == m["apk_signer_sha256"], "APK_CERT")
    badge = output("aapt", "dump", "badging")
    names = re.findall(r"^package: name='([^']+)' versionCode='([0-9]+)' versionName='([^']+)'", badge, re.M)
    require(names == [("com.wangzan101.mika.dev", str(m["apk_versionCode"]), m["apk_versionName"])]
            and re.search(r"^native-code: .*'arm64-v8a'", badge, re.M), "APK_ID_VERSION_ABI")
    with zipfile.ZipFile(path) as archive:
        stamps = [i for i in archive.infolist() if i.filename == "assets/mika-build/git_sha.txt"]
        require(len(stamps) == 1 and stamps[0].file_size == 41 and
                archive.read(stamps[0]) == (m["git_sha"] + "\n").encode(), "APK_GIT_STAMP")
    require(digest() == m["apk_sha256"], "APK_CHANGED")


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("manifest", type=Path)
    p.add_argument("--mode", choices=("history", "final"), default="final")
    p.add_argument("--git-sha")
    p.add_argument("--apk", type=Path)
    p.add_argument("--relay", type=Path)
    p.add_argument("--live-report", type=Path, help="fresh receipt from the trusted SSH verification session")
    args = p.parse_args()
    m = read_report(args.manifest)
    if args.mode == "history":
        print(json.dumps(dict(status="HISTORY_ONLY", publish_allowed=False,
                              field_errors=len(verify_release_manifest(m)))))
        return
    final_status(m, args.git_sha)
    require(args.apk and args.relay and args.live_report, "MISSING_ARTIFACT_PROOF")
    # A saved receipt is a cross-check, not a replacement for a fresh SSH check.
    check_live_report(read_report(args.live_report), m)
    check_executable(args.relay, args.relay, m["relay_sha256"], args.git_sha)
    inspect_apk(args.apk, m)
    print(json.dumps(dict(status="FINAL_BUNDLE_MATCH", git_sha=args.git_sha, apk_sha256=m["apk_sha256"],
                          apk_signer_sha256=PIN, relay_sha256=m["relay_sha256"])))


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, subprocess.SubprocessError, zipfile.BadZipFile, IndexError) as exc:
        reason = str(exc) if isinstance(exc, ValueError) and re.fullmatch("[A-Z_]+", str(exc)) else type(exc).__name__
        raise SystemExit("FINAL_BUNDLE_REJECTED:" + reason)
