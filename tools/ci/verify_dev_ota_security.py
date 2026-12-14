"""C01-2: bind the Dev OTA workflow to its real single-pointer publisher.

Run via: bash MIKA_V4.4/08_TEST_CASES/TEST_RUNNER_GUARDS.sh py tools/ci verify_dev_ota_security 5
No SSH or signing keys: only the JSON encoder and local filesystem code execute.
"""
import hashlib
import importlib.util
import json
import os
import pathlib
import subprocess
import sys
import tempfile
import textwrap
import unittest
from unittest.mock import patch

ROOT = pathlib.Path(__file__).resolve().parents[2]
WF = ROOT / ".github/workflows/dev-ota.yml"
SPEC = importlib.util.spec_from_file_location("publisher", ROOT / "companions/relay/ops/dev_ota_pointer.py")
ota = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(ota)

PIN = "be3a31fffe937464a5aa5e65b253a01fa100bb4eb3e002fee343d5a8affc6590"
NAME = "fixed-pin.apk"
ORIGIN = "https://primary.example.test:8091"
URL = f"{ORIGIN}/api/v1/app/apk/{NAME}"
NOTES = '中文 "quoted"\n\\path\na literal $VAR'
OLD, NEW = b"old APK bytes", b"new APK bytes"


class TestDevOtaSecurity(unittest.TestCase):
    def setUp(self):
        self.raw = WF.read_text(encoding="utf-8")
        self.job = self.raw.split("\n  publish_dev_ota:\n", 1)[1]

    def test_no_sshpass_or_root_or_disabled_host_check(self):
        self.assertNotIn("sshpass", self.raw)
        self.assertNotIn("StrictHostKeyChecking=no", self.raw)
        self.assertNotIn("VPS_USER:-root", self.raw)
        self.assertIn("StrictHostKeyChecking=yes", self.raw)
        self.assertNotIn("UserKnownHostsFile=/dev/null", self.raw)
        self.assertNotIn("root@", self.raw)
        for name in ("DEPLOY_USER", "DEPLOY_KEY", "KNOWN_HOSTS"):
            self.assertIn("secrets.MIKA_VPS_" + name, self.job)
        self.assertIn("OPTS=(-o BatchMode=yes -o StrictHostKeyChecking=yes", self.job)

    def test_workflow_verifies_before_upload_and_rolls_back_on_public_failure(self):
        # Check the publish job, not matching comments or a different job.
        script = "\n".join(line.strip() for line in self.job.splitlines()
                           if not line.lstrip().startswith("#"))
        expected = (
            "set -euo pipefail",
            "PIN=" + PIN,
            'test "$EXPECTED_SIGNER_SHA256" = "$PIN"',
            '"$EXPECTED_APK_SHA256" "dist/$APK_NAME" | sha256sum --check --status',
            'SIGNER=$(apksigner verify --print-certs "dist/$APK_NAME"',
            'test "$SIGNER" = "$PIN"',
            "set -euo pipefail",
            'OPS="companions/relay/ops"',
            'python3 "$OPS/verify_dev_ota.py" --primary "$PRIMARY" --mirror "$MIRROR" --download-url "$PIN_URL" "$@"',
            'verify > dist/live-before.json',
            "mktemp -d '$RELAY_DIR/.upload.XXXXXXXX'",
            'trap cleanup EXIT',
            'scp "${OPTS[@]}" "dist/$NAME" "$HOST:$REMOTE/artifact.apk"',
            'scp "${OPTS[@]}" dist/latest.json "$HOST:$REMOTE/latest.json"',
            'scp "${OPTS[@]}" "$OPS/dev_ota_pointer.py" "$HOST:$REMOTE/pointer.py"',
            "RUN=\"python3 '$REMOTE/pointer.py' --ota-root '$RELAY_DIR' --static-root '$PIN_DIR'",
            "$RUN publish --apk '$REMOTE/artifact.apk' --manifest '$REMOTE/latest.json'",
            'if ! verify --version "$VC" --sha256 "$SUM" --size "$SIZE" --download-apk; then',
            "$RUN rollback --expected '$NEW' --previous '$OLD'",
            "verify > dist/live-restored.json",
            "cmp dist/live-before.json dist/live-restored.json",
            "exit 1",
        )
        self.assertEqual([s for s in script.splitlines() if s.startswith("scp ")],
                         [s for s in expected if s.startswith("scp ")])
        for step in expected:
            _, found, script = script.partition(step)
            self.assertTrue(found, f"missing or out-of-order OTA guard: {step}")

    def staged_fixture(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        base = pathlib.Path(tmp.name)
        self.root, self.static, self.dist = base / "ota", base / "public", base / "dist"
        for path in (self.root / "releases", self.static, self.dist):
            path.mkdir(parents=True)
        self.args = (self.root, self.static, NAME, ORIGIN)
        self.acl = lambda path, mode: None  # no deployment accounts on a test runner
        old = dict(versionCode=88, versionName="0.6.4", min_supported_versionCode=80, release_notes="",
                   sha256=hashlib.sha256(OLD).hexdigest(), size=len(OLD), apk_download_url=URL)
        (self.static / NAME).write_bytes(OLD)
        (self.static / "latest.json").write_text(json.dumps(old))
        self.first = ota.adopt_existing(*self.args, old["sha256"], acl=self.acl)
        self.upload, self.record = self.dist / "artifact.apk", self.dist / "latest.json"
        self.upload.write_bytes(NEW)
        (self.dist / "live-before.json").write_text(json.dumps(old))
        # Run only the exact Python manifest encoder from the workflow. Neither
        # the shell steps nor any inherited credentials enter this subprocess.
        encoder = self.job.split("python3 - <<'PY_OTA'\n", 1)[1].split("\n          PY_OTA", 1)[0]
        self.assertRegex(encoder, r"\bjson\.dumps?\(")
        env = dict(VC="89", VN="0.6.5", SIZE=str(len(NEW)), SUM=hashlib.sha256(NEW).hexdigest(),
                   PIN_NAME=NAME, PIN_URL=URL, NOTES=NOTES)
        subprocess.run([sys.executable, "-IB", "-c", textwrap.dedent(encoder)], cwd=base,
                       env=env, check=True, timeout=10)
        self.meta = dict(old, versionCode=89, versionName="0.6.5", filename=NAME, size=len(NEW),
                         sha256=env["SUM"], release_notes=NOTES)
        self.assertEqual(json.loads(self.record.read_bytes()), self.meta)

    def publish(self):
        return ota.publish(*self.args, self.upload, self.record, acl=self.acl)

    def check_live(self, generation, content):
        self.assertEqual(ota.read_pointer(self.root), generation)
        for name in ("latest.json", NAME):
            self.assertTrue((self.static / name).samefile(self.root / "current" / name))
        self.assertEqual((self.static / NAME).read_bytes(), content)
        meta = json.loads((self.static / "latest.json").read_bytes())
        self.assertEqual(meta["sha256"], hashlib.sha256(content).hexdigest())
        self.assertEqual(generation, f'{meta["versionCode"]}-{meta["sha256"]}')

    def test_atomic_staging_and_json_encoder(self):
        self.staged_fixture()
        generation = "89-" + self.meta["sha256"]
        release = self.root / "releases" / generation
        rename, replace = os.rename, os.replace

        def commit_directory(src, dst):
            self.check_live(self.first, OLD)
            self.assertFalse(release.exists())
            self.assertEqual(dst, release)
            self.assertEqual(src.parent.parent, release.parent)
            self.assertEqual(src.parent.stat().st_mode & 0o777, 0o700)
            self.assertEqual((src / NAME).read_bytes(), NEW)
            self.assertEqual(json.loads((src / "latest.json").read_bytes()), self.meta)
            return rename(src, dst)

        def swap_pointer(src, dst):
            self.check_live(self.first, OLD)
            self.assertEqual(dst, self.root / "current")
            self.assertTrue(src.is_symlink())
            self.assertEqual(os.readlink(src), "releases/" + generation)
            self.assertEqual((release / NAME).read_bytes(), NEW)
            self.assertEqual(json.loads((release / "latest.json").read_bytes()), self.meta)
            return replace(src, dst)

        with patch.object(os, "rename", side_effect=commit_directory) as stage, \
                patch.object(os, "replace", side_effect=swap_pointer) as swap:
            self.assertEqual(self.publish(), (self.first, generation))
            stage.assert_called_once()
            swap.assert_called_once()
        self.check_live(generation, NEW)
        with self.assertRaisesRegex(ValueError, "current generation changed"):
            ota.rollback(*self.args, self.first, self.first)
        self.check_live(generation, NEW)
        ota.rollback(*self.args, generation, self.first)
        self.check_live(self.first, OLD)

    def test_same_size_bad_upload_never_promotes(self):
        self.staged_fixture()
        self.upload.write_bytes(b"x" * len(NEW))
        with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
            self.publish()
        self.check_live(self.first, OLD)
        self.assertEqual([p.name for p in (self.root / "releases").iterdir()], [self.first])

    def test_failed_pointer_swap_preserves_both_routes_and_allows_retry(self):
        self.staged_fixture()
        with patch.object(os, "replace", side_effect=OSError("swap failed")), \
                self.assertRaisesRegex(OSError, "swap failed"):
            self.publish()
        self.check_live(self.first, OLD)
        old, new = self.publish()
        self.assertEqual(old, self.first)
        self.check_live(new, NEW)


if __name__ == "__main__":
    unittest.main()
