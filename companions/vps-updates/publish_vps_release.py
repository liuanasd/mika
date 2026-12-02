#!/usr/bin/env python3
"""
Generate a GitHub-Releases-compatible static directory for Mika's private VPS update endpoint.

Example:
  python publish_vps_release.py \
      --apk app/build/outputs/apk/debug/app-debug.apk \
      --version 0.1.54 \
      --base-url https://your-vps-domain:8091/mika \
      --out ./vps-mika-updates

Then sync `./vps-mika-updates/` to `/srv/mika-updates/` on your VPS (served by Caddy `/mika/*`).
"""

from __future__ import annotations

import argparse
import datetime as dt
import hashlib
import json
import shutil
from pathlib import Path


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def main() -> int:
    ap = argparse.ArgumentParser(description="Build static VPS update metadata & APK layout for Mika")
    ap.add_argument("--apk", required=True, help="Path to built APK file")
    ap.add_argument("--version", required=True, help="Version string (e.g. 0.1.54)")
    ap.add_argument("--base-url", required=True, help="Public HTTPS base URL (e.g. https://your-vps:8091/mika)")
    ap.add_argument("--out", required=True, help="Output directory to sync to /srv/mika-updates")
    ap.add_argument("--notes", default="Private self-hosted Mika build.", help="Release notes markdown")
    args = ap.parse_args()

    apk_src = Path(args.apk).resolve()
    if not apk_src.is_file():
        raise SystemExit(f"APK not found: {apk_src}")

    ver = args.version.strip().lstrip("vV")
    tag = f"v{ver}"
    apk_name = f"Mika-{tag}.apk"
    base = args.base_url.strip().rstrip("/")
    out_root = Path(args.out).resolve()
    dl_dir = out_root / "releases" / "download" / tag
    dl_dir.mkdir(parents=True, exist_ok=True)

    apk_dst = dl_dir / apk_name
    shutil.copy2(apk_src, apk_dst)

    digest = sha256_file(apk_dst)
    size = apk_dst.stat().st_size
    (dl_dir / "SHA256SUMS.txt").write_text(f"{digest}  {apk_name}\n", encoding="utf-8")

    payload = {
        "tag_name": tag,
        "name": f"Mika {ver} (Private VPS)",
        "html_url": f"{base}/releases/tag/{tag}",
        "published_at": dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "prerelease": False,
        "body": args.notes,
        "assets": [
            {
                "name": apk_name,
                "browser_download_url": f"{base}/releases/download/{tag}/{apk_name}",
                "size": size,
                "digest": f"sha256:{digest}",
            }
        ],
    }
    latest_file = out_root / "releases" / "latest"
    latest_file.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    print(f"Prepared VPS release {tag} in {out_root}")
    print(f"  JSON : {latest_file}")
    print(f"  APK  : {apk_dst} ({size} bytes)")
    print(f"  SHA  : sha256:{digest}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
