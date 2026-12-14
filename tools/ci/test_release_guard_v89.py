"""No signing, deployment, live service, or real device: fail-closed release checks."""
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

from tools.ci import verify_live_relay as relay
from tools.ci import verify_release_bundle as bundle


ROOT = Path(__file__).resolve().parents[2]
CHECK = ROOT / "tools/ci/verify_live_relay.py"
FINAL = ROOT / "tools/ci/verify_release_bundle.py"
HISTORY = ROOT / "MIKA_V4.4/release_manifest.json"
REV, SUM = "a" * 40, "b" * 64


def candidate():
    return dict(git_sha=REV, apk_sha256="c" * 64, apk_signer_sha256=bundle.PIN,
                relay_sha256=SUM, release_status="FINAL_ACCEPTED", manual_qa="PASS",
                apk_versionName="0.6.4", apk_versionCode=89, apk_size=12345,
                test_results={k: "PASS" for k in bundle.REQUIRED_CASES})


def run_cli(args, **kwargs):
    return subprocess.run([sys.executable, "-B", *args], text=True, capture_output=True, timeout=10, **kwargs)


class ReleaseGuard(unittest.TestCase):
    def test_history_is_readable_never_accepted_as_final(self):
        historical = run_cli([FINAL, HISTORY, "--mode", "history"])
        self.assertEqual(historical.returncode, 0)
        self.assertEqual(json.loads(historical.stdout)["status"], "HISTORY_ONLY")
        self.assertFalse(json.loads(historical.stdout)["publish_allowed"])
        self.assertNotEqual(run_cli([FINAL, HISTORY]).returncode, 0)

    def test_no_short_hashes_pending_qa_wrong_signer_or_stale_revision(self):
        m = candidate()
        bundle.final_status(m, REV)  # eligibility only; no artifact proof yet
        for field in ("git_sha", "apk_sha256", "apk_signer_sha256", "relay_sha256"):
            self.assertIn("INVALID_" + field.upper(), bundle.verify_release_manifest(dict(m, **{field: "x"})))
        for change in (dict(release_status="DEV_OTA_READY"), dict(manual_qa="PENDING_MANUAL_QA"),
                       dict(apk_signer_sha256="d" * 64), dict(git_sha="e" * 40), dict(apk_versionCode=88),
                       dict(test_results=dict(m["test_results"], T34="BLOCKED")), dict(blocked_reason="not ready")):
            with self.assertRaises(ValueError):
                bundle.final_status(dict(m, **change), REV)

    def test_final_cli_requires_artifact_proof_and_no_ambiguous_json(self):
        with tempfile.TemporaryDirectory() as tmp:
            manifest = Path(tmp) / "candidate.json"
            manifest.write_text(json.dumps(candidate()))
            result = run_cli([FINAL, manifest, "--git-sha", REV])
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("MISSING_ARTIFACT_PROOF", result.stderr)
            manifest.write_text('{"release_status":"HOLD",' + json.dumps(candidate())[1:])
            result = run_cli([FINAL, manifest, "--git-sha", REV])
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("DUPLICATE_KEY", result.stderr)

    def test_ssh_zero_without_valid_same_build_receipt_fails(self):
        report = dict(status="LIVE_RELAY_VERIFIED", pid=10, invocation_id="2" * 32, memory_peak_bytes=1234,
                      relay_sha256=SUM, git_sha=REV)
        args = [CHECK, "--check-stdin", SUM, REV]
        self.assertEqual(run_cli(args, input=json.dumps(report)).returncode, 0)
        for body in ("", "{}", "[]", json.dumps(dict(report, pid=0)), json.dumps(dict(report, git_sha="d"*40)),
                     json.dumps(dict(report, relay_sha256="a"*64)), json.dumps(dict(report, memory_peak_bytes=relay.CAP+1))):
            self.assertNotEqual(run_cli(args, input=body).returncode, 0)

    def test_process_generation_change_stops_even_if_digest_is_identical(self):
        with patch.object(relay, "service_state", side_effect=[(17, "1"*32, 100), (17, "2"*32, 100)]), \
                patch.object(relay.os, "readlink", return_value=str(relay.BINARY)), \
                patch.object(relay, "check_executable"):
            with self.assertRaisesRegex(ValueError, "UNIT_CHANGED"):
                relay.verify_live(SUM, REV)

    @unittest.skipUnless(sys.platform == "linux", "Linux process permissions")
    def test_unreadable_live_exe_refuses_no_privilege_retry(self):
        # Only our disposable child is made non-dumpable. The OS itself must
        # deny this reader; a privileged test runner uses an absent PID instead.
        code = ("import ctypes,time; "
                "assert ctypes.CDLL(None).prctl(4,0,0,0,0)==0; print('ready',flush=True); time.sleep(15)")
        with tempfile.TemporaryDirectory() as tmp, subprocess.Popen(
                [sys.executable, "-I", "-B", "-c", code], stdout=subprocess.PIPE) as child:
            try:
                self.assertEqual(child.stdout.readline(), b"ready\n")
                pid = child.pid
                try:
                    os.readlink(f"/proc/{pid}/exe")
                except PermissionError:
                    reason = "PermissionError"
                else:
                    pid, reason = 2147483647, "FileNotFoundError"
                # Simulate systemd metadata only; /proc is real and read only.
                systemctl = Path(tmp) / "systemctl"
                systemctl.write_text("#!/bin/sh\nprintf '%s\\n' ActiveState=active MainPID=%s "
                                     "InvocationID=%s MemoryPeak=100 MemoryMax=67108864\n" % ("%s",pid,"a"*32))
                systemctl.chmod(0o700)
                r = run_cli([CHECK, SUM, REV], env={"PATH": tmp})
                self.assertNotEqual(r.returncode, 0)
                self.assertIn("LIVE_RELAY_CHECK_FAILED:" + reason, r.stderr)
                self.assertNotIn("sudo", CHECK.read_text())
            finally:
                child.terminate()

    def test_both_workflow_stages_verify_pid_build_and_explicit_state(self):
        text = (ROOT / ".github/workflows/dev-ota.yml").read_text()
        first, rest = text.split("\n  build_dev_apk:\n", 1)
        publish = rest.split("\n  publish_dev_ota:\n", 1)[1]
        self.assertIn("default: HOLD", first)
        self.assertIn("test \"$RELEASE_STATUS\" = DEV_OTA_READY", first)
        self.assertIn("inputs.release_status == 'DEV_OTA_READY'", publish)
        for stage in (first, publish):
            self.assertIn("set -euo pipefail", stage)
            self.assertIn("python3 -I -B - '$RELAY_SHA' '$GITHUB_SHA'", stage)
            self.assertIn('--check-stdin "$RELAY_SHA" "$GITHUB_SHA"', stage)
            self.assertIn('"$VPS_USER" != root', stage)
        self.assertLess(publish.index("--check-stdin"), publish.index('scp "'))
        self.assertIn(bundle.PIN, publish)
        self.assertIn("assets/mika-build/git_sha.txt", publish)
        self.assertIn("arm64-v8a", rest)


if __name__ == "__main__":
    unittest.main()
