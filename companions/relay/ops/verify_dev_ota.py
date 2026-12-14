#!/usr/bin/env python3
"""Verify the paired public manifests and, on promotion, the pinned APK bytes."""
import argparse
import hashlib
import json
import re
import time
import urllib.parse
import urllib.request

FIELDS = ("versionCode", "sha256", "size", "apk_download_url")
CHUNK = 1024 * 1024
DOWNLOAD_SECONDS = 360


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *unused_args, **unused_kwargs):
        return None


def https_url(url):
    parts = urllib.parse.urlsplit(url)
    if not url.isascii() or not url.isprintable() or any(c in url for c in " ?#\\") \
            or parts.scheme != "https" or not parts.hostname or parts.username is not None \
            or "%" in parts.netloc or parts.netloc.endswith(":") or parts.port == 0:
        raise ValueError("invalid pinned HTTPS URL")
    return parts


def check_routes(primary, mirror, download_url):
    origin, second, apk = map(https_url, (primary, mirror, download_url))
    if origin.path != "/api/v1/app/latest" or second.path != "/mika-relay/ota/latest.json":
        raise ValueError("unexpected public manifest route")
    if apk.netloc != origin.netloc or not re.fullmatch(
            r"/api/v1/app/apk/[A-Za-z0-9][A-Za-z0-9_.-]{0,96}\.apk", apk.path):
        raise ValueError("download must use the pinned primary origin and APK route")


def request(url):
    return urllib.request.Request(url, headers={"Cache-Control": "no-cache", "Accept-Encoding": "identity"})


def check_response(response, url):
    if response.status != 200 or response.geturl() != url:
        raise ValueError("unexpected public status or URL")
    if response.headers.get("Content-Encoding", "identity").lower() != "identity":
        raise ValueError("unexpected public content encoding")


def read_manifest(opener, url):
    with opener.open(request(url), timeout=15) as response:
        check_response(response, url)
        body = response.read(8193)
    if len(body) > 8192:
        raise ValueError("public manifest exceeds byte bound")
    data = json.loads(body)
    value = {k: data[k] for k in FIELDS}
    if any(type(value[k]) is not int or value[k] < 1 for k in ("versionCode", "size")):
        raise ValueError("invalid public version or size")
    if not isinstance(value["sha256"], str) or not re.fullmatch(r"[a-f0-9]{64}", value["sha256"]):
        raise ValueError("manifest did not carry a SHA-256")
    return value


def verify_apk(opener, url, size, sha256):
    # Both the URL and the byte bound come from the verified build, never
    # from a response. Hash in bounded chunks; probe one byte past the end.
    digest, seen = hashlib.sha256(), 0
    deadline = time.monotonic() + DOWNLOAD_SECONDS
    with opener.open(request(url), timeout=30) as response:
        check_response(response, url)
        length = response.headers.get("Content-Length")
        if length is not None and length != str(size):
            raise ValueError("public APK Content-Length mismatch")
        while True:
            block = response.read1(min(CHUNK, size - seen + 1))
            if time.monotonic() > deadline:
                raise TimeoutError("public APK download deadline exceeded")
            if not block:
                break
            seen += len(block)
            if seen > size:
                raise ValueError("public APK exceeds expected size")
            digest.update(block)
    if seen != size:
        raise ValueError("public APK truncated")
    if digest.hexdigest() != sha256:
        raise ValueError("public APK SHA-256 mismatch")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--primary", required=True)
    parser.add_argument("--mirror", required=True)
    parser.add_argument("--download-url", required=True)
    parser.add_argument("--version", type=int)
    parser.add_argument("--sha256")
    parser.add_argument("--size", type=int)
    parser.add_argument("--download-apk", action="store_true",
                        help="also stream the artifact against the locally verified build")
    args = parser.parse_args()
    if args.download_apk and None in (args.version, args.sha256, args.size):
        parser.error("--download-apk requires --version, --sha256 and --size")
    check_routes(args.primary, args.mirror, args.download_url)
    opener = urllib.request.build_opener(NoRedirect())
    a, b = (read_manifest(opener, u) for u in (args.primary, args.mirror))
    if a != b:
        raise SystemExit("public OTA manifests differ")
    for k, expected in (("versionCode", args.version), ("sha256", args.sha256),
                        ("size", args.size), ("apk_download_url", args.download_url)):
        if expected is not None and a[k] != expected:
            raise SystemExit(f"public OTA field does not match verified artifact: {k}")
    if args.download_apk:
        verify_apk(opener, args.download_url, args.size, args.sha256)
    print(json.dumps(a, separators=(",", ":")))


if __name__ == "__main__":
    main()
