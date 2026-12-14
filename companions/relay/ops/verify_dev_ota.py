#!/usr/bin/env python3
"""Check the exact four public OTA fields without trusting redirects."""
import argparse
import json
import urllib.request

FIELDS = ("versionCode", "sha256", "size", "apk_download_url")


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *unused_args, **unused_kwargs):
        return None


def read_manifest(opener, url):
    with opener.open(urllib.request.Request(url, headers={"Cache-Control": "no-cache"}), timeout=15) as response:
        body = response.read(8193)
    if len(body) > 8192:
        raise ValueError("public manifest exceeds byte bound")
    data = json.loads(body)
    value = {k: data[k] for k in FIELDS}
    if type(value["versionCode"]) is not int or type(value["size"]) is not int:
        raise ValueError("version or size has the wrong JSON type")
    if not isinstance(value["sha256"], str) or len(value["sha256"]) != 64:
        raise ValueError("manifest did not carry a SHA-256")
    return value


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--primary", required=True)
    parser.add_argument("--mirror", required=True)
    parser.add_argument("--download-url", required=True)
    parser.add_argument("--version", type=int)
    parser.add_argument("--sha256")
    parser.add_argument("--size", type=int)
    args = parser.parse_args()
    if not all(v.startswith("https://") for v in (args.primary, args.mirror, args.download_url)):
        parser.error("all URLs must use TLS")
    opener = urllib.request.build_opener(NoRedirect())
    a, b = (read_manifest(opener, u) for u in (args.primary, args.mirror))
    if a != b:
        raise SystemExit("public OTA manifests differ")
    for k, expected in (("versionCode", args.version), ("sha256", args.sha256),
                        ("size", args.size), ("apk_download_url", args.download_url)):
        if expected is not None and a[k] != expected:
            raise SystemExit(f"public OTA field does not match verified artifact: {k}")
    print(json.dumps(a, separators=(",", ":")))


if __name__ == "__main__":
    main()
