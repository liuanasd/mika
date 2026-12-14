#!/usr/bin/env python3
"""Read-only Linux VPS attestation. Run over pinned SSH via python3 -I -B -.
No flags to select a different unit or executable. Never installs tools, starts a
service, reads process memory/environment, or copies the executable off-host.
"""
import hashlib
import json
import mmap
import os
import re
import stat
import subprocess
import sys
from pathlib import Path

UNIT = "mika-relay"
BINARY = Path("/opt/mika-relay/mika-relay")
CAP = 64 << 20
# Go 1.18+ inline build metadata on linux/amd64, as read by debug/buildinfo.
HEADER = b"\xff Go buildinf:\x08\x02" + bytes(16)
START = bytes.fromhex("3077af0c9274080241e1c107e6d618e6")
END = bytes.fromhex("f932433186182072008242104116d8f2")


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def unique_object(pairs):
    require(len(pairs) == len(dict(pairs)), "DUPLICATE_KEY")
    return dict(pairs)


def check_live_report(live, m):
    require(live.get("status") == "LIVE_RELAY_VERIFIED" and live.get("git_sha") == m["git_sha"]
            and live.get("relay_sha256") == m["relay_sha256"] and type(live.get("pid")) is int and live["pid"] > 0
            and isinstance(live.get("invocation_id"), str) and re.fullmatch("[a-f0-9]{32}", live["invocation_id"])
            and type(live.get("memory_peak_bytes")) is int and 0 < live["memory_peak_bytes"] <= CAP, "RELAY_REPORT")


def inline_string(data, pos):
    length = 0
    for shift in (0, 7, 14):
        b = data[pos]
        pos += 1
        length |= (b & 127) << shift
        if b < 128:
            require(0 < length <= 65536 and pos + length <= len(data), "BUILDINFO_LENGTH")
            return data[pos:pos + length], pos + length
    raise ValueError("BUILDINFO_LENGTH")


def check_revision(data, revision):
    # The independently supplied SHA-256 binds *every byte*. Refuse unknown
    # formats, ambiguous records, standalone string matches and dirty builds.
    pos = data.find(HEADER)
    require(data[:6] == b"\x7fELF\x02\x01" and data[18:20] == b"\x3e\x00"
            and pos >= 0 and pos % 16 == 0 and data.find(HEADER, pos + 1) < 0, "BUILDINFO_HEADER")
    version, pos = inline_string(data, pos + len(HEADER))
    mod, _ = inline_string(data, pos)
    require(version.startswith(b"go1.") and mod.startswith(START) and mod.endswith(END), "BUILDINFO_FRAME")
    lines = mod[16:-16].decode("utf-8").splitlines()
    require(lines and lines[0] == "path\tgithub.com/wangzan101/Mika/companions/relay", "BINARY_PACKAGE")
    for key, value in (("GOOS", "linux"), ("GOARCH", "amd64"), ("vcs", "git"),
                       ("vcs.revision", revision), ("vcs.modified", "false")):
        prefix = "build\t" + key + "="
        require([line for line in lines if line.startswith(prefix)] == [prefix + value], "BUILDINFO_MISMATCH")


def check_executable(exe, disk, expected, revision):
    require(re.fullmatch("[0-9a-f]{64}", expected) and re.fullmatch("[0-9a-f]{40}", revision), "INVALID_ID")
    with exe.open("rb") as fp:
        before = os.fstat(fp.fileno())
        require(stat.S_ISREG(before.st_mode) and 0 < before.st_size <= CAP and
                os.path.samestat(before, disk.lstat()), "WRONG_EXECUTABLE")
        with mmap.mmap(fp.fileno(), 0, access=mmap.ACCESS_READ) as data:
            require(hashlib.sha256(data).hexdigest() == expected, "EXECUTABLE_HASH")
            check_revision(data, revision)
        require(os.path.samestat(before, exe.stat()) and os.path.samestat(before, disk.lstat())
                and before.st_ctime_ns == os.fstat(fp.fileno()).st_ctime_ns, "EXECUTABLE_CHANGED")


def service_state():
    fields = "ActiveState,MainPID,InvocationID,MemoryMax,MemoryPeak"
    raw = subprocess.check_output(["systemctl", "show", UNIT, "--property=" + fields],
                                  stderr=subprocess.DEVNULL, text=True, timeout=8)
    state = dict(line.split("=", 1) for line in raw.splitlines())
    require(state["ActiveState"] == "active" and re.fullmatch("[1-9][0-9]*", state["MainPID"])
            and re.fullmatch("[0-9a-f]{32}", state["InvocationID"]), "UNIT_NOT_ACTIVE")
    require(0 < int(state["MemoryPeak"]) <= CAP and 0 < int(state["MemoryMax"]) <= CAP, "MEMORY_LIMIT")
    return int(state["MainPID"]), state["InvocationID"], int(state["MemoryPeak"])


def verify_live(expected, revision):
    pid, invocation, _ = service_state()
    exe = Path(f"/proc/{pid}/exe")
    require(os.readlink(exe) == str(BINARY), "PROCESS_PATH")
    check_executable(exe, BINARY, expected, revision)
    pid2, invocation2, peak = service_state()
    require((pid, invocation) == (pid2, invocation2) and os.readlink(exe) == str(BINARY)
            and exe.samefile(BINARY), "UNIT_CHANGED")
    return dict(status="LIVE_RELAY_VERIFIED", pid=pid, invocation_id=invocation, memory_peak_bytes=peak,
                git_sha=revision, relay_sha256=expected)


if __name__ == "__main__":
    try:
        if len(sys.argv) == 4 and sys.argv[1] == "--check-stdin":
            # A zero SSH exit code without an explicit, matching proof is not success.
            _, _, digest, revision = sys.argv
            raw = sys.stdin.buffer.read(4097)
            require(0 < len(raw) <= 4096, "RECEIPT_SIZE")
            receipt = json.loads(raw.decode("utf-8"), object_pairs_hook=unique_object)
            require(isinstance(receipt, dict) and re.fullmatch("[0-9a-f]{64}", digest)
                    and re.fullmatch("[0-9a-f]{40}", revision), "RECEIPT_FORMAT")
            check_live_report(receipt, {"git_sha": revision, "relay_sha256": digest})
        else:
            require(len(sys.argv) == 3, "EXPECTED_SHA_AND_REVISION")
            receipt = verify_live(*sys.argv[1:])
        print(json.dumps(receipt, separators=(",", ":")))
    except (OSError, IndexError, KeyError, ValueError, subprocess.SubprocessError) as exc:
        reason = str(exc) if isinstance(exc, ValueError) and re.fullmatch("[A-Z_]+", str(exc)) else type(exc).__name__
        raise SystemExit("LIVE_RELAY_CHECK_FAILED:" + reason)
