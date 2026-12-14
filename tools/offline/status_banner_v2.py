#!/usr/bin/env python3
"""Offline C12 ceremony: prepare exact bytes, verify an external signature and seal.
No private key argument, release authority, system clock inference or publication step.
"""
import argparse
import base64
import ctypes
import ctypes.util
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import sys
import tempfile
import unicodedata

DOMAIN = b"MIKA-RESOURCE-MANIFEST-V2\0"
SPKI_PREFIX = bytes.fromhex("302a300506032b6570032100")
MAX_SEQUENCE = (1 << 53) - 1
MAX_VERSION = (1 << 31) - 1
MAX_SECOND = 253_402_300_799
TEST_ID = "06e3fd8fda29bb60ab59557de61edb0aecdb231134be30e75b455f8e1b792fa9"
# A future reviewed release must pin approved SPKI SHA-256 values and disjoint inclusive
# sequence intervals in source. No option, environment variable or document adds an authority.
APPROVED_INTERVALS = ()


def check(ok, code):
    if not ok:
        raise ValueError(code)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def encode(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def integer(value, limit, minimum=1):
    check(type(value) is int and minimum <= value <= limit, "integer_range")
    return value


def unique(pairs):
    check(len(pairs) == len(dict(pairs)), "duplicate_field")
    return dict(pairs)


def parse(raw):
    # Strict UTF-8 precludes UTF-16 autodetection and replacement of invalid sequences.
    return json.loads(raw.decode("utf-8"), object_pairs_hook=unique)


def read(path, cap):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "rb") as f:
        info = os.fstat(fd)
        check(stat.S_ISREG(info.st_mode) and 0 < info.st_size <= cap, "file_type_or_size")
        data = f.read(cap + 1)
        check(len(data) == info.st_size, "incomplete_read")
        return data


def export(path, data):
    # Offline output only. Publish a complete inode without overwriting any existing file.
    check(path.name != "status-banner-v2.json", "never_write_the_live_name")
    with tempfile.NamedTemporaryFile(dir=path.parent) as f:
        f.write(data)
        f.flush()
        os.fchmod(f.fileno(), 0o400)
        os.fsync(f.fileno())
        os.link(f.name, path)


def public_verifier(der, expected, sequence, test_only):
    check(len(der) == 44 and der.startswith(SPKI_PREFIX), "wrong_spki")
    check(digest(der) == expected, "fingerprint_mismatch")
    if test_only:
        check(expected == TEST_ID, "public_fixture_only")
    else:
        check(expected != TEST_ID and 1 <= len(APPROVED_INTERVALS) <= 2, "production_disabled")
        check(sum(1 for _, lo, hi in APPROVED_INTERVALS if lo <= sequence <= hi) == 1 and
              any(expected == key and lo <= sequence <= hi for key, lo, hi in APPROVED_INTERVALS),
              "unapproved_key_sequence")
    lib = ctypes.util.find_library("sodium")
    check(lib, "libsodium_required")
    sodium = ctypes.CDLL(lib)
    check(sodium.sodium_init() >= 0, "sodium_unavailable")
    point = sodium.crypto_core_ed25519_is_valid_point
    point.argtypes = [ctypes.c_char_p]
    raw = der[12:]
    check(point(raw) == 1, "invalid_public_point")
    verify = sodium.crypto_sign_verify_detached
    verify.argtypes = [ctypes.c_char_p, ctypes.c_char_p, ctypes.c_ulonglong, ctypes.c_char_p]

    def verify_signature(message, signature):
        check(len(signature) == 64 and verify(signature, message, len(message), raw) == 0, "bad_signature")
    return verify_signature


def prepare(review, key_id, previous, target, test_only):
    # No opaque payloads, paths, URLs, scripts, configurable domains or user-supplied message bytes.
    check(type(review) is dict and set(review) == {
        "min_version_code", "max_version_code", "release_id", "sequence",
        "issued_at", "expires_at", "bannerText",
    }, "review_fields")
    lo = integer(review["min_version_code"], MAX_VERSION)
    hi = integer(review["max_version_code"], MAX_VERSION)
    check(lo <= integer(target, MAX_VERSION) <= hi, "wrong_target")
    seq = integer(review["sequence"], MAX_SEQUENCE)
    check(seq > integer(previous, MAX_SEQUENCE - 1, 0), "not_newer")
    start = integer(review["issued_at"], MAX_SECOND)
    end = integer(review["expires_at"], MAX_SECOND)
    check(1 <= end - start <= 86_400, "invalid_validity_span")
    rid, text = review["release_id"], review["bannerText"]
    check(type(rid) is str and re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,63}", rid)
          and rid.lower() != "builtin", "invalid_release")
    check(type(text) is str and 1 <= len(text) <= 80 and text.strip() == text and
          all(unicodedata.category(c) not in ("Cc", "Cf", "Cs", "Zl", "Zp") for c in text), "invalid_text")
    if test_only:
        check(text.startswith("TEST ONLY ") and rid.startswith("fixture-only-"), "fixture_label_required")
    payload = encode({"bannerText": text})
    manifest = encode({
        "version": 2, "resource": "status-banner", "package_name": "com.wangzan101.mika.dev", "channel": "dev",
        "min_version_code": lo, "max_version_code": hi, "key_id": key_id, "release_id": rid, "sequence": seq,
        "issued_at": start, "expires_at": end, "payload_size": len(payload), "payload_sha256": digest(payload),
    })
    check(len(manifest) <= 16 * 1024 and len(payload) <= 48 * 1024, "oversize")
    return DOMAIN + manifest, payload


def run(a):
    review = parse(read(a.review, 16 * 1024))
    message, payload = prepare(review, a.fingerprint, a.previous_sequence, a.target_version_code, a.rfc8032_test_only)
    verify_signature = public_verifier(read(a.spki, 44), a.fingerprint, review["sequence"], a.rfc8032_test_only)
    result = {
        "operation": a.action, "test_only": a.rfc8032_test_only, "publish_authorized": False,
        "trusted_time_checked": False, "signature_verified": False, "key_id": a.fingerprint,
        "sequence": review["sequence"], "signing_request_sha256": digest(message),
        "payload_sha256": digest(payload), "manifest_sha256": digest(message[len(DOMAIN):]),
    }
    if a.action == "prepare":
        export(a.out, message)
        return result

    check(digest(message) == a.approved_request_sha256, "approval_mismatch")
    if a.action == "seal":
        signature = read(a.signature, 64)
    else:
        wire = read(a.envelope, 96 * 1024)
        fields = parse(wire)
        check(type(fields) is dict and type(fields.get("signature_b64")) is str, "signature_field")
        signature = base64.b64decode(fields["signature_b64"], validate=True)
    verify_signature(message, signature)
    # This producer accepts only its exact canonical profile, a strict subset of the wire contract.
    canonical = encode({name: base64.b64encode(data).decode("ascii") for name, data in (
        ("manifest_b64", message[len(DOMAIN):]), ("signature_b64", signature), ("payload_b64", payload),
    )})
    check(len(canonical) <= 96 * 1024, "oversize_envelope")
    if a.action == "seal":
        export(a.out, canonical)
    else:
        check(canonical == wire, "not_the_reviewed_envelope")
    result.update(signature_verified=True, envelope_sha256=digest(canonical), envelope_bytes=len(canonical))
    return result


def main():
    p = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    actions = p.add_subparsers(required=True, dest="action")
    for act in ("prepare", "seal", "verify"):
        sub = actions.add_parser(act, allow_abbrev=False)
        sub.add_argument("--rfc8032-test-only", action="store_true")
        sub.add_argument("--spki", type=Path, required=True)
        sub.add_argument("--fingerprint", required=True)
        sub.add_argument("--review", type=Path, required=True)
        sub.add_argument("--previous-sequence", type=int, required=True)
        sub.add_argument("--target-version-code", type=int, required=True)
        if act != "verify":
            sub.add_argument("--out", type=Path, required=True)
        if act != "prepare":
            sub.add_argument("--approved-request-sha256", required=True)
            sub.add_argument("--signature" if act == "seal" else "--envelope", type=Path, required=True)
    try:
        print(json.dumps(run(p.parse_args()), sort_keys=True))
    except (ValueError, TypeError, OSError, AttributeError, RecursionError) as exc:
        # Never echo malformed review text, binary input, paths, or third-party diagnostics.
        reason = str(exc) if type(exc) is ValueError and re.fullmatch(r"[a-z_]+", str(exc)) else "invalid_input_or_io"
        print(json.dumps({"rejected": reason}), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
