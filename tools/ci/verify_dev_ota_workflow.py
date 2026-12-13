"""C01-1 static gate: dev-ota workflow must split build/publish with a serial
concurrency lock, an 8g Kotlin daemon heap, warm build caches and build timing.

Run via: bash MIKA_V4.4/08_TEST_CASES/TEST_RUNNER_GUARDS.sh py tools/ci verify_dev_ota_workflow 2
"""
import pathlib
import unittest

import yaml

# Resolve from this file so the guard (which cds into tools/ci) still finds the workflow.
WF = pathlib.Path(__file__).resolve().parents[2] / ".github" / "workflows" / "dev-ota.yml"


class TestDevOtaWorkflowSplit(unittest.TestCase):
    def setUp(self):
        self.raw = WF.read_text(encoding="utf-8")
        self.doc = yaml.safe_load(self.raw)

    def test_concurrency_and_split_jobs(self):
        self.assertIn("concurrency", self.doc)
        self.assertFalse(self.doc["concurrency"]["cancel-in-progress"])
        jobs = self.doc["jobs"]
        self.assertIn("build_dev_apk", jobs)
        self.assertIn("publish_dev_ota", jobs)
        self.assertEqual(jobs["publish_dev_ota"]["needs"], "build_dev_apk")

    def test_kotlin_heap_8g_and_cache(self):
        self.assertIn("-Xmx8g", self.raw)
        self.assertIn("--build-cache", self.raw)
        self.assertIn("build_seconds", self.raw)


if __name__ == "__main__":
    unittest.main()