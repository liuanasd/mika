#!/usr/bin/env python3
"""Install one reviewed, device/tenant-bound native browsing grant offline.

No listening service and no access secrets. The seed task must belong to a
still-authorized device and have completed a genuine verified general read.
Run only after an operator-backed, sqlite3 .backup snapshot of this database.
"""
import argparse
import hashlib
import pathlib
import re
import sqlite3
import sys


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--db", required=True, type=pathlib.Path)
    p.add_argument("--backup", required=True, type=pathlib.Path)
    p.add_argument("--backup-sha256", required=True)
    p.add_argument("--verified-task", required=True)
    p.add_argument("--package", required=True)
    p.add_argument("--signer-sha256", required=True)
    p.add_argument("--alias", required=True, action="append")
    a = p.parse_args()
    hex64 = r"[0-9a-f]{64}"
    if (not re.fullmatch(hex64, a.signer_sha256)
            or not re.fullmatch(hex64, a.backup_sha256)
            or not re.fullmatch(r"task_[A-Za-z0-9_-]{12,75}", a.verified_task)
            or len(a.package) > 160
            or not re.fullmatch(r"[a-z][a-z0-9_]*(?:\.[a-z][a-z0-9_]*){1,11}", a.package)
            or any(a.package == x or a.package.startswith(x+".") for x in
                   ("android", "com.android", "com.google.android", "com.wangzan101.mika"))):
        raise ValueError("invalid exact grant identity")
    aliases = set(" ".join(x.lower().strip().split()) for x in a.alias)
    if len(aliases)>4 or any(not 2<=len(x)<=64 or len(x.encode())>128 or
                              not all(c.isalpha() or c.isdigit() or c in " -_" for c in x)
                              for x in aliases):
        raise ValueError("invalid reviewed aliases")
    dbpath = a.db.resolve(strict=True)
    backup = a.backup.resolve(strict=True)
    if dbpath.samefile(backup):
        raise ValueError("backup must be a separate SQLite snapshot")
    with backup.open("rb") as f:
        h=hashlib.sha256()
        for block in iter(lambda: f.read(256*1024), b""):
            h.update(block)
        if h.hexdigest() != a.backup_sha256:
            raise ValueError("backup hash mismatch")
    ident_sql = """SELECT t.tenant_id,t.device_id FROM control_tasks t
      JOIN control_devices d ON d.id=t.device_id JOIN control_users u ON u.id=d.user_id
      JOIN control_general_result_proposals p ON p.task_id=t.id AND p.confirmed=1
      WHERE t.id=? AND t.workflow_id='general_explore' AND t.status='VERIFIED_DONE'
      AND d.revoked=0 AND t.tenant_id=COALESCE(u.tenant_id,'default')"""
    with sqlite3.connect(backup.as_uri()+"?mode=ro&immutable=1",uri=True) as prev:
        if prev.execute("PRAGMA quick_check").fetchall()!=[("ok",)]:
            raise ValueError("backup integrity check failed")
        prior=prev.execute(ident_sql,(a.verified_task,)).fetchall()
    if len(prior)!=1:
        raise ValueError("missing unique authorized source task in backup")
    con=sqlite3.connect(dbpath.as_uri()+"?mode=rw",uri=True,isolation_level=None,timeout=5)
    try:
        con.execute("PRAGMA foreign_keys=ON")
        con.execute("BEGIN IMMEDIATE")
        current=con.execute(ident_sql,(a.verified_task,)).fetchall()
        if current!=prior: raise ValueError("device or tenancy changed")
        tenant,device=current[0]
        for alias in sorted(aliases):
            existing=con.execute("SELECT app_package FROM control_general_app_registry WHERE alias=?",(alias,)).fetchone()
            if existing and existing!=(a.package,): raise ValueError("alias owned by different package")
            con.execute("INSERT OR IGNORE INTO control_general_app_registry(alias,app_package) VALUES(?,?)",(alias,a.package))
        if con.execute("SELECT COUNT(*) FROM control_general_app_registry").fetchone()[0]>64:
            raise ValueError("registry capacity exceeded")
        existing=con.execute("SELECT signer_sha256 FROM control_general_app_grants WHERE tenant_id=? AND device_id=? AND app_package=?",(tenant,device,a.package)).fetchone()
        if existing and existing!=(a.signer_sha256,): raise ValueError("existing signer differs; refusing replacement")
        con.execute("INSERT OR IGNORE INTO control_general_app_grants(tenant_id,device_id,app_package,signer_sha256) VALUES(?,?,?,?)",(tenant,device,a.package,a.signer_sha256))
        con.commit()
        print(f"backup_quick_check=ok backup_sha256={a.backup_sha256} "
              f"device_scope={hashlib.sha256(device.encode()).hexdigest()[:12]} "
              f"tenant_scope={hashlib.sha256(tenant.encode()).hexdigest()[:12]} "
              f"authorized_package={a.package} aliases={len(aliases)} no_writes_to_apps=true")
    finally:
        con.close()


if __name__=="__main__":
    try:
        main()
    except (ValueError,sqlite3.Error,OSError) as exc:
        sys.exit(f"grant refused: {exc}")
