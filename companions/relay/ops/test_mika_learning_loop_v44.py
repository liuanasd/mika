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

    def test_approval_digest_requires_wire_sha256(self):
        for malformed in ("z" * 64, "A" * 64, "a" * 63, "a" * 65,
                          "a" * 63 + "\n", " " * 64, None, 1, b"a" * 64):
            with self.subTest(value=malformed):
                self.assertFalse(verify_approval_digest(malformed, malformed))
                self.assertFalse(verify_approval_digest("a" * 64, malformed))

    def test_canary_invalid_inputs_are_not_health_decisions(self):
        for score in (False, True, None, "75", -1, 101, float("nan"),
                      float("inf"), float("-inf"), 10**400):
            with self.subTest(score=score), self.assertRaisesRegex(ValueError, "INVALID_CANARY_EVIDENCE"):
                evaluate_canary_health(score, 3)
        for count in (False, True, None, "3", -1, 3.0, 3.1, float("nan"), float("inf")):
            with self.subTest(count=count), self.assertRaisesRegex(ValueError, "INVALID_CANARY_EVIDENCE"):
                evaluate_canary_health(80, count)

    def test_canary_thresholds_are_unchanged(self):
        for score, count, expected in (
                (0, 0, "keep_canary"), (100, 2, "keep_canary"),
                (0, 3, "auto_rollback"), (39.99, 3, "auto_rollback"),
                (40, 3, "keep_canary"), (74.99, 3, "keep_canary"),
                (75, 3, "promote_active"), (100, 3, "promote_active")):
            with self.subTest(score=score, count=count):
                self.assertEqual(evaluate_canary_health(score, count), expected)

    def test_open_seed_license_gate(self):
        self.assertTrue(validate_dataset_license("UI-Genie-Agent-16k", "MIT"))
        self.assertTrue(validate_dataset_license("AndroidControl", "Apache-2.0"))
        self.assertFalse(validate_dataset_license("AITW", "UNKNOWN"))
        self.assertFalse(validate_dataset_license("OpenMobile-Data-v2", "UNVERIFIED"))

if __name__ == "__main__":
    unittest.main()
