"""Prepare a verified Mika APK release; never installs or uploads an APK.

Use the trusted Android SDK aapt and apksigner tools. The caller must supply the
known signer fingerprint from the intended update channel and the installed
versionCode. This tool will not modify an existing release directory.
"""
from __future__ import annotations

import argparse
import datetime as dt
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
from urllib.parse import urlsplit

from publish_vps_release import sha256_file

PACKAGE = "com.wangzan101.mika"
SHA = re.compile(r"[a-fA-F0-9]{64}\Z")
VERSION = re.compile(r"[0-9]+\.[0-9]+\.[0-9]+\Z")


def tool_output(tool: Path, *args: str) -> str:
    tool = tool.resolve(strict=True)
    if not tool.is_file():
        raise ValueError("SDK tool is not a file")
    proc = subprocess.run([str(tool), *args], capture_output=True, text=True,
                          errors="replace", timeout=120, check=False)
    if proc.returncode != 0:
        raise ValueError(f"{tool.name} rejected the APK")
    return proc.stdout


def inspect(apk: Path, apksigner: Path, aapt: Path) -> tuple[str, int, str]:
    cert = tool_output(apksigner, "verify", "--print-certs", str(apk))
    signers = re.findall(r"^Signer #\d+ certificate SHA-256 digest:\s*([a-fA-F0-9]{64})\s*$",
                         cert, re.M)
    if len(signers) != 1:
        raise ValueError("expected exactly one APK signer")
    badging = tool_output(aapt, "dump", "badging", str(apk))
    found = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", badging, re.M)
    if not found or found[1] != PACKAGE:
        raise ValueError("not the expected Mika application ID")
    return found[3], int(found[2]), signers[0].lower()


def verify_apk_signer(apk_path: Path, expected_sha256: str, apksigner: Path | None = None) -> str:
    """C01-2 gate: reject any APK whose signer cert SHA-256 differs from the channel key.

    Returns the lowercase fingerprint; raises ValueError("SIGNER_MISMATCH ...") on drift.
    """
    if not SHA.fullmatch(expected_sha256):
        raise ValueError("expected signer fingerprint must be 64 hex chars")
    tool = apksigner if apksigner is not None else Path(shutil.which("apksigner") or "apksigner")
    cert = tool_output(tool, "verify", "--print-certs", str(apk_path))
    found = re.search(r"^Signer #1 certificate SHA-256 digest:\s*([a-fA-F0-9]{64})\s*$", cert, re.M)
    if not found:
        raise ValueError("apksigner did not report a signer certificate")
    actual = found.group(1).lower()
    if actual != expected_sha256.lower():
        raise ValueError(f"SIGNER_MISMATCH {actual} != {expected_sha256.lower()}")
    return actual


def atomic_write_json(path: Path, payload: dict) -> None:
    """C01-2 gate: readers never observe a half-written manifest.

    Writes a sibling .tmp, fsyncs it, keeps a .bak of the previous manifest, then
    os.replace() swaps atomically on the same filesystem.
    """
    path = Path(path)
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(json.dumps(payload, ensure_ascii=False, separators=(",", ":")) + "\n",
                   encoding="utf-8")
    fsync_file(tmp)
    if path.exists():
        shutil.copyfile(path, path.with_name(path.name + ".bak"))
    os.replace(tmp, path)


def url_base(value: str) -> str:
    parts = urlsplit(value)
    if (parts.scheme != "https" or not parts.hostname or parts.username is not None
            or parts.password is not None or parts.query or parts.fragment
            or not re.fullmatch(r"(?:/[a-zA-Z0-9_-]+)*/?", parts.path)):
        raise ValueError("release base URL must be HTTPS, without credentials, query, or fragment")
    return value.rstrip("/")


def fsync_file(path: Path) -> None:
    with path.open("r+b") as f:
        os.fsync(f.fileno())


def build(args: argparse.Namespace) -> dict:
    if not VERSION.fullmatch(args.version) or not SHA.fullmatch(args.signer) or args.current_code < 1:
        raise ValueError("invalid version, signer fingerprint, or current versionCode")
    source = args.apk.resolve(strict=True)
    if not source.is_file() or source.suffix.lower() != ".apk":
        raise ValueError("expected an existing APK file")
    base = url_base(args.base_url)
    tag = f"v{args.version}"
    name = f"Mika-{tag}.apk"
    with tempfile.TemporaryDirectory(prefix="mika-verify-") as td:
        # Verification and hashing refer to the same private copy.
        candidate = Path(td) / "candidate.apk"
        shutil.copyfile(source, candidate)
        version, code, signer = inspect(candidate, args.apksigner, args.aapt)
        if signer != args.signer.lower():
            raise ValueError("APK signer differs from the intended update channel")
        if version != args.version or code <= args.current_code:
            raise ValueError("APK metadata does not match a strictly newer update")
        digest, size = sha256_file(candidate), candidate.stat().st_size
        payload = {
            "tag_name": tag, "name": f"Mika {version}", "prerelease": False,
            "mika_version_code": code, "mika_signer_sha256": signer,
            "published_at": dt.datetime.now(dt.timezone.utc).isoformat(timespec="seconds"),
            "html_url": f"{base}/releases/tag/{tag}", "body": args.notes,
            "assets": [{"name": name, "browser_download_url": f"{base}/releases/download/{tag}/{name}",
                        "size": size, "digest": f"sha256:{digest}"}],
        }
        if args.check_only:
            return payload

        releases = args.out.resolve() / "releases"
        downloads = releases / "download"
        downloads.mkdir(parents=True, exist_ok=True)
        lock = releases / ".publish.lock"
        fd = os.open(lock, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        os.close(fd)
        try:
            latest = releases / "latest"
            if latest.exists():
                previous = json.loads(latest.read_text(encoding="utf-8"))
                if (type(previous.get("mika_version_code")) is not int
                        or code <= previous["mika_version_code"]
                        or previous.get("mika_signer_sha256") != signer):
                    raise ValueError("existing channel is not a verified older release of the same signer")
            final_dir = downloads / tag
            if final_dir.exists():
                raise ValueError("refusing to replace an immutable release tag")
            with tempfile.TemporaryDirectory(prefix=".stage-", dir=releases) as staging:
                stage = Path(staging)
                assets = stage / "assets"
                assets.mkdir()
                asset = assets / name
                shutil.copyfile(candidate, asset)
                if sha256_file(asset) != digest:
                    raise ValueError("staged copy failed digest verification")
                sums = assets / "SHA256SUMS.txt"
                sums.write_text(f"{digest}  {name}\n", encoding="utf-8")
                pending = stage / "latest"
                pending.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
                for path in (asset, sums, pending):
                    fsync_file(path)
                assets.rename(final_dir)
                # Readers never see the index before its verified asset is in place.
                os.replace(pending, latest)
        finally:
            lock.unlink()
        return payload


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--apk", type=Path, required=True)
    p.add_argument("--apksigner", type=Path, required=True)
    p.add_argument("--aapt", type=Path, required=True)
    p.add_argument("--version", required=True)
    p.add_argument("--current-code", type=int, required=True)
    p.add_argument("--signer", required=True)
    p.add_argument("--base-url", required=True)
    p.add_argument("--out", type=Path, required=True)
    p.add_argument("--notes", default="")
    p.add_argument("--check-only", action="store_true")
    args = p.parse_args()
    try:
        payload = build(args)
    except (OSError, ValueError, subprocess.SubprocessError) as exc:
        p.exit(1, f"Release rejected: {exc}\n")
    print(json.dumps({"verified": True, "check_only": args.check_only, "code": payload["mika_version_code"],
                      "tag": payload["tag_name"], "asset": payload["assets"][0]}, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
