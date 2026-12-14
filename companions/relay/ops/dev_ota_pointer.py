#!/usr/bin/env python3
"""Stage or roll back a single-pointer Dev OTA release on the existing VPS.

The caller verifies the Android signer before upload. This program never reads
a keystore, changes a proxy, calls systemctl, or accesses a database.
"""
import argparse
import fcntl
import hashlib
import json
import os
import pathlib
import re
import shutil
import stat
import subprocess
import tempfile
import urllib.parse

GEN = re.compile(r"[1-9][0-9]{0,9}-[a-f0-9]{64}")
APK = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,96}\.apk")
SHA = re.compile(r"[a-f0-9]{64}")
READERS = ("caddy", "mika-relay")


def digest(path):
    # The production release host runs Python 3.9; file_digest requires 3.11.
    result = hashlib.sha256()
    with path.open("rb") as fp:
        for block in iter(lambda: fp.read(1024 * 1024), b""):
            result.update(block)
    return result.hexdigest()


def manifest(path):
    with path.open("rb") as fp:
        blob = fp.read(8193)
    if len(blob) > 8192:
        raise ValueError("manifest size exceeds limit")
    return json.loads(blob)


def sync_dir(path):
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def sync_file(path):
    with path.open("rb") as fp:
        os.fsync(fp.fileno())


def atomic_link(target, destination):
    with tempfile.TemporaryDirectory(dir=destination.parent, prefix=".ota-link-") as tmp:
        # The existing fixed OTA directory inherits a read-only owner entry.
        # Only newly created private staging directories are adjusted.
        os.chmod(tmp, 0o700)
        link = pathlib.Path(tmp) / "link"
        link.symlink_to(target)
        os.replace(link, destination)
        sync_dir(destination.parent)


def set_reader_acl(path, mode):
    for account in READERS:
        subprocess.run(["setfacl", "-m", f"u:{account}:{mode}", str(path)], check=True)


def verify_manifest(meta, apk_name, public_origin):
    if not APK.fullmatch(apk_name) or meta.get("filename") != apk_name:
        raise ValueError("unexpected APK filename")
    if type(meta.get("versionCode")) is not int or not 1 <= meta["versionCode"] <= 2147483647:
        raise ValueError("invalid versionCode")
    if type(meta.get("min_supported_versionCode")) is not int \
            or not 1 <= meta["min_supported_versionCode"] <= meta["versionCode"]:
        raise ValueError("invalid minimum versionCode")
    if not isinstance(meta.get("versionName"), str) or not 1 <= len(meta["versionName"]) <= 24:
        raise ValueError("invalid versionName")
    if not isinstance(meta.get("release_notes"), str) or len(meta["release_notes"]) > 4000:
        raise ValueError("invalid notes")
    if not isinstance(meta.get("sha256"), str) or not SHA.fullmatch(meta["sha256"]):
        raise ValueError("invalid APK SHA-256")
    if type(meta.get("size")) is not int or meta["size"] < 1:
        raise ValueError("invalid APK size")
    origin = urllib.parse.urlsplit(public_origin)
    if origin.scheme != "https" or not origin.hostname or origin.username is not None \
            or any((origin.path, origin.query, origin.fragment)):
        raise ValueError("invalid public origin")
    if meta.get("apk_download_url") != public_origin + "/api/v1/app/apk/" + apk_name:
        raise ValueError("unexpected APK URL")


def checked_generation(ota_root, generation, apk_name, public_origin):
    if not GEN.fullmatch(generation):
        raise ValueError("invalid generation")
    release = ota_root / "releases" / generation
    if not stat.S_ISDIR(release.lstat().st_mode):
        raise ValueError("not a release directory")
    record, apk = release / "latest.json", release / apk_name
    if not all(stat.S_ISREG(p.lstat().st_mode) for p in (record, apk)):
        raise ValueError("release files must be regular files")
    meta = manifest(record)
    verify_manifest(meta, apk_name, public_origin)
    if generation != f'{meta["versionCode"]}-{meta["sha256"]}' or apk.stat().st_size != meta["size"]:
        raise ValueError("generation metadata does not match artifact")
    return release, meta


def read_pointer(ota_root):
    value = os.readlink(ota_root / "current")
    generation = value.removeprefix("releases/")
    if value != f"releases/{generation}" or not GEN.fullmatch(generation):
        raise ValueError("invalid current pointer")
    return generation


def stage(ota_root, source, meta, apk_name, public_origin, acl=set_reader_acl):
    verify_manifest(meta, apk_name, public_origin)
    if not stat.S_ISREG(source.lstat().st_mode) or source.stat().st_size != meta["size"]:
        raise ValueError("uploaded APK size mismatch")
    generation = f'{meta["versionCode"]}-{meta["sha256"]}'
    releases = ota_root / "releases"
    if not stat.S_ISDIR(releases.lstat().st_mode):
        raise ValueError("invalid release root")
    release = releases / generation
    if release.exists():
        existing, previous = checked_generation(ota_root, generation, apk_name, public_origin)
        if previous != meta or digest(existing / apk_name) != meta["sha256"]:
            raise ValueError("existing generation mismatch")
        return generation
    # No file in this temporary directory is reachable via the active pointer.
    with tempfile.TemporaryDirectory(dir=releases, prefix=".stage-") as stage_parent:
        os.chmod(stage_parent, 0o700)
        staging = pathlib.Path(stage_parent) / "release"
        staging.mkdir(mode=0o750)
        dest = staging / apk_name
        shutil.copyfile(source, dest)
        if dest.stat().st_size != meta["size"] or digest(dest) != meta["sha256"]:
            raise ValueError("uploaded APK SHA-256 mismatch")
        meta_file = staging / "latest.json"
        wire = (json.dumps(meta, separators=(",", ":"), ensure_ascii=False) + "\n").encode()
        if len(wire) > 8192:
            raise ValueError("manifest size exceeds limit")
        meta_file.write_bytes(wire)
        for p in (dest, meta_file):
            p.chmod(0o640)
            acl(p, "r--")
            sync_file(p)
        acl(staging, "--x")
        sync_dir(staging)
        os.rename(staging, release)
        sync_dir(releases)
    return generation


def require_static_links(ota_root, static_root, apk_name):
    for name in ("latest.json", apk_name):
        if os.readlink(static_root / name) != str(ota_root / "current" / name):
            raise ValueError("static route does not share the generation pointer")


def adopt_existing(ota_root, static_root, apk_name, public_origin, expected_sha, acl=set_reader_acl):
    if not SHA.fullmatch(expected_sha) or os.path.lexists(ota_root / "current"):
        raise ValueError("bootstrap requires a known existing release and no pointer")
    source_meta = static_root / "latest.json"
    source_apk = static_root / apk_name
    for p in (source_meta, source_apk):
        if not stat.S_ISREG(p.lstat().st_mode):
            raise ValueError("bootstrap expects existing regular files")
    meta = dict(manifest(source_meta), filename=apk_name)
    if meta.get("sha256") != expected_sha:
        raise ValueError("bootstrap SHA-256 does not match the live VC88")
    generation = stage(ota_root, source_apk, meta, apk_name, public_origin, acl)
    # Hard-link old files for exact and fast restoration; permissions and old
    # content are preserved. The old Relay legacy layout remains untouched.
    saved = static_root / f".before-pointer-{generation}"
    saved.mkdir(mode=0o700)
    saved.chmod(0o700)
    for p in (source_meta, source_apk):
        os.link(p, saved / p.name)
    sync_dir(saved)
    try:
        atomic_link(f"releases/{generation}", ota_root / "current")
        for p in (source_meta, source_apk):
            atomic_link(ota_root / "current" / p.name, p)
        require_static_links(ota_root, static_root, apk_name)
    except BaseException:
        for p in (source_meta, source_apk):
            backup = saved / p.name
            if backup.exists():
                os.replace(backup, p)
        sync_dir(static_root)
        (ota_root / "current").unlink(missing_ok=True)
        sync_dir(ota_root)
        raise
    return generation


def checked_rollback_target(ota_root, generation, apk_name, public_origin):
    original, meta = checked_generation(ota_root, generation, apk_name, public_origin)
    if digest(original / apk_name) != meta["sha256"]:
        raise ValueError("rollback APK SHA-256 mismatch")
    return meta


def publish(ota_root, static_root, apk_name, public_origin, uploaded_apk, uploaded_meta, acl=set_reader_acl):
    require_static_links(ota_root, static_root, apk_name)
    old = read_pointer(ota_root)
    # A same-size corrupt APK cannot be restored if the public check fails.
    # Hash it locally under the promotion lock, not over the network.
    current = checked_rollback_target(ota_root, old, apk_name, public_origin)
    meta = manifest(uploaded_meta)
    verify_manifest(meta, apk_name, public_origin)
    if meta["versionCode"] <= max(88, current["versionCode"]):
        raise ValueError("candidate versionCode is not monotonic")
    new = stage(ota_root, uploaded_apk, meta, apk_name, public_origin, acl)
    atomic_link(f"releases/{new}", ota_root / "current")
    return old, new


def rollback(ota_root, static_root, apk_name, public_origin, expected, previous):
    require_static_links(ota_root, static_root, apk_name)
    if read_pointer(ota_root) != expected:
        raise ValueError("current generation changed; rollback refused")
    checked_rollback_target(ota_root, previous, apk_name, public_origin)
    atomic_link(f"releases/{previous}", ota_root / "current")


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--ota-root", type=pathlib.Path, required=True)
    p.add_argument("--static-root", type=pathlib.Path, required=True)
    p.add_argument("--apk-name", required=True)
    p.add_argument("--public-origin", required=True)
    sub = p.add_subparsers(dest="action", required=True)
    sub.add_parser("bootstrap").add_argument("--expected-sha", required=True)
    pub = sub.add_parser("publish")
    pub.add_argument("--apk", type=pathlib.Path, required=True)
    pub.add_argument("--manifest", type=pathlib.Path, required=True)
    rb = sub.add_parser("rollback")
    rb.add_argument("--expected", required=True)
    rb.add_argument("--previous", required=True)
    a = p.parse_args()
    # Initialize this lock once, owned by the deployment account. Updates are
    # serialized on the VPS even if an earlier Actions run was interrupted.
    flags = os.O_RDWR | os.O_NOFOLLOW
    with os.fdopen(os.open(a.ota_root / ".promotion.lock", flags), "r+") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        args = (a.ota_root, a.static_root, a.apk_name, a.public_origin)
        if a.action == "bootstrap":
            print(json.dumps({"current": adopt_existing(*args, a.expected_sha)}))
        elif a.action == "publish":
            old, new = publish(*args, a.apk, a.manifest)
            print(json.dumps({"previous": old, "current": new}))
        else:
            rollback(*args, a.expected, a.previous)
            print(json.dumps({"current": a.previous}))


if __name__ == "__main__":
    main()
