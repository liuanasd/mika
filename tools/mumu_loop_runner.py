import fcntl, hashlib, pathlib, time
from contextlib import contextmanager

@contextmanager
def acquire_serial_lock(lock_dir: pathlib.Path, serial: str):
    lock_dir.mkdir(parents=True, exist_ok=True)
    digest = hashlib.sha256(serial.encode("utf-8")).hexdigest()[:16]
    lock_path = lock_dir / f"adb-{digest}.lock"
    f = open(lock_path, "w", encoding="utf-8")
    try:
        fcntl.flock(f.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        f.write(f"{serial}\n")
        f.flush()
        yield lock_path
    finally:
        try:
            fcntl.flock(f.fileno(), fcntl.LOCK_UN)
        finally:
            f.close()

def build_trace_record(git_sha: str, apk_sha: str, serial: str, case_id: str, passed: bool) -> dict:
    anon_device = hashlib.sha256(serial.encode("utf-8")).hexdigest()[:12]
    return {
        "git_sha": git_sha,
        "apk_sha256": apk_sha,
        "device_anon_id": anon_device,
        "case_id": case_id,
        "passed": bool(passed),
        "ts": int(time.time()),
    }
