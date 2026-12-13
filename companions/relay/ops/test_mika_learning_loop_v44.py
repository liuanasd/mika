import unittest
from companions.relay.ops.open_seed_importer import (
    evaluate_canary_health,
    validate_dataset_license,
    verify_approval_digest,
)

class TestMikaLearningLoopV44(unittest.TestCase):
    def test_approval_digest_binding(self):
        h = "a" * 64
        self.assertTrue(verify_approval_digest(h, h))
        self.assertFalse(verify_approval_digest(h, "b" * 64))

    def test_canary_auto_rollback_below_40(self):
        self.assertEqual(evaluate_canary_health(38.0, 5), "auto_rollback")
        self.assertEqual(evaluate_canary_health(82.0, 5), "promote_active")
        self.assertEqual(evaluate_canary_health(20.0, 2), "keep_canary")

    def test_open_seed_license_gate(self):
        self.assertTrue(validate_dataset_license("UI-Genie-Agent-16k", "MIT"))
        self.assertTrue(validate_dataset_license("AndroidControl", "Apache-2.0"))
        self.assertFalse(validate_dataset_license("AITW", "UNKNOWN"))
        self.assertFalse(validate_dataset_license("OpenMobile-Data-v2", "UNVERIFIED"))

if __name__ == "__main__":
    unittest.main()
