#!/usr/bin/env python3
import os
import tempfile
import unittest

import watchdog as wd


class HeartbeatAndAccessibilityTests(unittest.TestCase):
    def test_phone_heartbeat_tracking(self):
        state = {}
        state = wd.update_phone_heartbeat(state, {"phone_connected": True}, now_ts=1000)
        self.assertEqual(state["last_phone_heartbeat_at"], 1000)
        self.assertEqual(state["heartbeat_miss_count"], 0)
        self.assertFalse(wd.heartbeat_stale(state, 120, now_ts=1100))
        self.assertTrue(wd.heartbeat_stale(state, 120, now_ts=1121))
        state = wd.update_phone_heartbeat(state, {"phone_connected": False}, now_ts=1122)
        self.assertEqual(state["heartbeat_miss_count"], 1)
        self.assertEqual(state["last_phone_heartbeat_at"], 1000)

    def test_empty_ui_alert_after_threshold(self):
        state = {}
        alert = None
        for _ in range(2):
            state, alert = wd.update_accessibility_watch(state, {"ui_tree": []}, empty_threshold=3)
            self.assertIsNone(alert)
        state, alert = wd.update_accessibility_watch(state, {"elements": []}, empty_threshold=3)
        self.assertIsNotNone(alert)
        self.assertEqual(alert["kind"], "ACCESSIBILITY_EMPTY_UI")
        self.assertEqual(state["empty_ui_count"], 0)

    def test_accessibility_drop_alert(self):
        state = {}
        alert = None
        for _ in range(3):
            state, alert = wd.update_accessibility_watch(
                state, {"accessibility": False}, fail_threshold=3
            )
        self.assertEqual(alert["kind"], "ACCESSIBILITY_DROP")
        # Nested accessibility detail object must not count as a drop by itself.
        state, alert = wd.update_accessibility_watch(state, {"accessibility": {"service": "x"}, "elements": [{"id": "a"}]})
        self.assertIsNone(alert)
        self.assertEqual(state["accessibility_fail_count"], 0)

    def test_write_local_alert(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "nested", "a.alert")
            ok = wd.write_local_alert(path, {"kind": "ACCESSIBILITY_DROP", "count": 3})
            self.assertTrue(ok)
            with open(path, encoding="utf-8") as f:
                line = f.read().strip()
            self.assertIn("ACCESSIBILITY_DROP", line)


if __name__ == "__main__":
    unittest.main()
