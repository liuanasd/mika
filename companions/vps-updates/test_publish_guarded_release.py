from argparse import Namespace
import hashlib
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import publish_guarded_release as release


class GuardedReleaseTest(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        apk = self.root / "sample.apk"
        apk.write_bytes(b"fixture-apk")
        self.args = Namespace(
            apk=apk, apksigner=self.root / "apksigner", aapt=self.root / "aapt",
            version="1.2.3", current_code=8, signer="a" * 64,
            base_url="https://example.invalid/mika", out=self.root / "out",
            notes="", check_only=False,
        )

    def build(self, code=9, signer="a" * 64):
        with patch.object(release, "inspect", return_value=("1.2.3", code, signer)):
            return release.build(self.args)

    def test_publish_writes_valid_index_only_with_verified_asset(self):
        payload = self.build()
        latest = self.args.out / "releases" / "latest"
        asset = self.args.out / "releases" / "download" / "v1.2.3" / "Mika-v1.2.3.apk"
        self.assertEqual(json.loads(latest.read_text(encoding="utf-8")), payload)
        self.assertEqual(payload["assets"][0]["digest"], "sha256:" + hashlib.sha256(asset.read_bytes()).hexdigest())

    def test_wrong_signer_and_non_increasing_code_do_not_publish(self):
        for code, signer in ((9, "b" * 64), (8, "a" * 64)):
            with self.subTest(code=code, signer=signer), self.assertRaises(ValueError):
                self.build(code=code, signer=signer)
            self.assertFalse(self.args.out.exists())

    def test_existing_verified_release_is_immutable(self):
        expected = self.build()
        with self.assertRaises(ValueError):
            self.build()
        self.assertEqual(expected, json.loads((self.args.out / "releases" / "latest").read_text(encoding="utf-8")))

    def test_check_only_does_not_write_release(self):
        self.args.check_only = True
        self.build()
        self.assertFalse(self.args.out.exists())


if __name__ == "__main__":
    unittest.main()
