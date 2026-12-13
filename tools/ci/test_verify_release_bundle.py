import unittest
from tools.ci.verify_release_bundle import verify_release_manifest

class TestVerifyReleaseBundle(unittest.TestCase):
    def test_manifest_passes_when_all_33_cases_and_hashes_present(self):
        m = {
            "git_sha": "35c9838360b38d8242bfed525a9ae2c25533c159",
            "apk_sha256": "a" * 64,
            "apk_signer_sha256": "b" * 64,
            "relay_sha256": "c" * 64,
            "test_results": {f"T{i:02d}": "PASS" for i in range(1, 34)},
        }
        self.assertEqual(verify_release_manifest(m), [])

    def test_manifest_fails_when_any_case_unverified(self):
        m = {
            "git_sha": "35c98383",
            "apk_sha256": "a" * 64,
            "apk_signer_sha256": "b" * 64,
            "relay_sha256": "",
            "test_results": {f"T{i:02d}": "PASS" for i in range(1, 33)},
        }
        errs = verify_release_manifest(m)
        self.assertIn("MISSING_RELAY_SHA256", errs)
        self.assertIn("CASE_T33_NOT_PASS:None", errs)

if __name__ == "__main__":
    unittest.main()
