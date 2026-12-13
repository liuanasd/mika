"""C01-2 static gate: the dev-ota publish path must use a deploy key with strict
host checking, signer + sha256 verification, and atomic staging swaps.

Run via: bash MIKA_V4.4/08_TEST_CASES/TEST_RUNNER_GUARDS.sh py tools/ci verify_dev_ota_security 2
"""
import pathlib
import unittest

WF = pathlib.Path(__file__).resolve().parents[2] / ".github" / "workflows" / "dev-ota.yml"


class TestDevOtaSecurity(unittest.TestCase):
    def setUp(self):
        self.raw = WF.read_text(encoding="utf-8")

    def test_no_sshpass_or_root_or_disabled_host_check(self):
        self.assertNotIn("sshpass", self.raw)
        self.assertNotIn("StrictHostKeyChecking=no", self.raw)
        self.assertNotIn("VPS_USER:-root", self.raw)
        self.assertIn("StrictHostKeyChecking=yes", self.raw)

    def test_atomic_staging_and_json_encoder(self):
        self.assertIn(".staging", self.raw)
        self.assertIn("mv -f", self.raw)
        self.assertIn("json.dumps", self.raw)
        self.assertIn("apksigner verify --print-certs", self.raw)


if __name__ == "__main__":
    unittest.main()