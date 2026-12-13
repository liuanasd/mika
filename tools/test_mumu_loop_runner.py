import pathlib, tempfile, unittest
from tools.mumu_loop_runner import acquire_serial_lock, build_trace_record

class TestMumuLoopRunner(unittest.TestCase):
    def test_serial_lock_enforces_concurrency_one(self):
        with tempfile.TemporaryDirectory() as td:
            d = pathlib.Path(td)
            with acquire_serial_lock(d, "127.0.0.1:16384"):
                with self.assertRaises(BlockingIOError):
                    with acquire_serial_lock(d, "127.0.0.1:16384"):
                        pass

    def test_trace_record_anonymizes_serial(self):
        rec = build_trace_record("35c98383", "deadbeef", "IQOO11S-REAL-SERIAL", "T01", True)
        self.assertNotIn("IQOO11S-REAL-SERIAL", str(rec))
        self.assertEqual(len(rec["device_anon_id"]), 12)
        self.assertTrue(rec["passed"])

if __name__ == "__main__":
    unittest.main()
