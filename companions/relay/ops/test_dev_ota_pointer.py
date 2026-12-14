import hashlib
import json
import pathlib
import tempfile
import unittest
from unittest.mock import patch

import dev_ota_pointer as ota

ORIGIN = "https://ota.example.test:8091"
NAME = "fixed-pin.apk"


class OtaPointerTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        root = pathlib.Path(self.tmp.name)
        self.ota, self.static, self.upload = root / "ota", root / "static", root / "upload"
        for path in (self.ota / "releases", self.static, self.upload):
            path.mkdir(parents=True)
        self.old_meta = self.fixture(self.static, 88, b"old signed APK", public_only=True)

    def fixture(self, directory, version, data, public_only=False):
        meta = dict(versionCode=version, versionName="0.6.4", min_supported_versionCode=80,
                    release_notes="", sha256=hashlib.sha256(data).hexdigest(), size=len(data),
                    apk_download_url=f"{ORIGIN}/api/v1/app/apk/{NAME}")
        if not public_only:
            meta["filename"] = NAME
        (directory / NAME).write_bytes(data)
        (directory / "latest.json").write_text(json.dumps(meta))
        return meta

    def bootstrap(self):
        return ota.adopt_existing(self.ota, self.static, NAME, ORIGIN, self.old_meta["sha256"],
                                  acl=lambda path, mode: None)

    def publish(self):
        return ota.publish(self.ota, self.static, NAME, ORIGIN,
                           self.upload / NAME, self.upload / "latest.json",
                           acl=lambda path, mode: None)

    def verify(self, code, data):
        live = ota.manifest(self.static / "latest.json")
        direct = ota.manifest(self.ota / "current" / "latest.json")
        self.assertEqual(live, direct)
        self.assertEqual(live["versionCode"], code)
        self.assertEqual(live["sha256"], hashlib.sha256(data).hexdigest())
        self.assertEqual((self.static / NAME).read_bytes(), data)

    def test_bootstrap_publish_rollback(self):
        first = self.bootstrap()
        self.verify(88, b"old signed APK")
        self.fixture(self.upload, 89, b"next signed APK")
        previous, current = self.publish()
        self.assertEqual(first, previous)
        self.verify(89, b"next signed APK")
        with self.assertRaisesRegex(ValueError, "current generation changed"):
            ota.rollback(self.ota, self.static, NAME, ORIGIN, previous, previous)
        ota.rollback(self.ota, self.static, NAME, ORIGIN, current, previous)
        self.verify(88, b"old signed APK")

    def test_bad_upload_never_changes_current(self):
        self.bootstrap()
        self.fixture(self.upload, 89, b"next signed APK")
        (self.upload / NAME).write_bytes(b"bad! signed APK")
        with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
            self.publish()
        self.verify(88, b"old signed APK")

    def test_corrupt_same_size_rollback_target_blocks_promotion(self):
        old = self.bootstrap()
        self.fixture(self.upload, 89, b"next signed APK")
        (self.ota / "current" / NAME).write_bytes(b"bad signed APK")
        with self.assertRaisesRegex(ValueError, "rollback APK SHA-256 mismatch"):
            self.publish()
        self.assertEqual(ota.read_pointer(self.ota), old)
        self.assertEqual(ota.manifest(self.static / "latest.json")["versionCode"], 88)
        self.assertEqual(list((self.ota / "releases").iterdir()), [self.ota / "releases" / old])

    def test_non_monotonic_never_changes_current(self):
        self.bootstrap()
        self.fixture(self.upload, 88, b"wrong signed APK")
        with self.assertRaisesRegex(ValueError, "not monotonic"):
            self.publish()
        self.verify(88, b"old signed APK")

    def test_partial_bootstrap_restores_current_channel(self):
        real = ota.atomic_link
        def injected(target, dest):
            if dest == self.static / NAME:
                raise OSError("simulated rename failure")
            return real(target, dest)
        with patch.object(ota, "atomic_link", side_effect=injected):
            with self.assertRaisesRegex(OSError, "simulated rename"):
                self.bootstrap()
        self.assertFalse((self.ota / "current").exists())
        self.assertFalse((self.static / "latest.json").is_symlink())
        self.assertEqual(ota.manifest(self.static / "latest.json"), self.old_meta)
        self.assertEqual((self.static / NAME).read_bytes(), b"old signed APK")

    def test_no_static_path_redirection(self):
        self.bootstrap()
        path = self.static / "latest.json"
        path.unlink()
        path.symlink_to(self.upload / "latest.json")
        self.fixture(self.upload, 89, b"next signed APK")
        with self.assertRaisesRegex(ValueError, "does not share"):
            self.publish()

if __name__ == "__main__":
    unittest.main()
