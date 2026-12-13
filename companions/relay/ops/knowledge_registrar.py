#!/usr/bin/env python3
"""Independent operator-only first enrollment. No Relay endpoints, recovery or key replacement."""
import base64
import hashlib
import hmac
import json
import os
from pathlib import Path
import secrets
import sqlite3
import stat
import subprocess
import sys
import time
from contextlib import closing

from knowledge_preflight import (Refused, SafeParser, check_hash, check_schema,
                                 need, snapshot_info)
from knowledge_witness import (_absent, _digest, _line, bind_witness, require_witness)


def sha(b):
    return hashlib.sha256(b).hexdigest()


def private_dir(p):
    st = p.lstat()
    need(p.is_absolute() and p.resolve(strict=True) == p and stat.S_ISDIR(st.st_mode)
         and st.st_uid == os.geteuid() and stat.S_IMODE(st.st_mode) == 0o700, 'DIRECTORY')


def create(p, data):
    private_dir(p.parent)
    fd = os.open(p, os.O_WRONLY | os.O_NOFOLLOW | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, 'wb') as f:
        f.write(data)
        f.flush()
        os.fsync(f.fileno())
    d = os.open(p.parent, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(d)
    finally:
        os.close(d)


def read(p, limit):
    private_dir(p.parent)
    with os.fdopen(os.open(p, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), 'rb') as f:
        st = os.fstat(f.fileno())
        need(stat.S_ISREG(st.st_mode) and st.st_nlink == 1 and st.st_uid == os.geteuid()
             and stat.S_IMODE(st.st_mode) == 0o600 and 0 < st.st_size <= limit, 'PROOF_PERMISSIONS')
        return f.read(limit)


def check_db(db):
    check_schema(db)
    need(db.execute("PRAGMA quick_check").fetchall() == [('ok',)], 'QUICK_CHECK')
    head = db.execute('SELECT generation,marker,frozen FROM control_knowledge_head').fetchall()
    need(len(head) == 1 and head[0][2] == 0 and _digest(head[0][1]), 'HEAD')
    return head[0][:2]


def empty(db):
    for suffix in ('device_keys', 'decisions', 'consents', 'decision_acks', 'challenges',
                   'reviews', 'revocations', 'publications', 'lineage', 'native_versions', 'page_shapes'):
        need(not db.execute('SELECT 1 FROM control_knowledge_' + suffix + ' LIMIT 1').fetchone(), 'NON_GENESIS')
    need(not db.execute('SELECT 1 FROM control_plan_learning_grants LIMIT 1').fetchone(), 'NON_GENESIS')


def trusted_snapshot(a):
    p = a.snapshot
    need(_digest(a.sha256) and not p.samefile(a.db), 'SNAPSHOT_REQUIRED')
    info = snapshot_info(p)
    check_hash(p, a.sha256)
    with closing(sqlite3.connect(p.as_uri() + '?mode=ro&immutable=1', uri=True)) as db:
        bind_witness(db)
        head = check_db(db)
        if a.action == 'first-genesis':
            empty(db)
    need(snapshot_info(p) == info, 'SNAPSHOT_CHANGED')
    return head


def binding(db, scope):
    need(_digest(scope), 'SCOPE')
    selected = [r for r in db.execute("""SELECT d.tenant_id,d.user_id,d.id,d.token_hash,d.fingerprint_hash
        FROM control_devices d JOIN control_users u ON u.id=d.user_id AND u.tenant_id=d.tenant_id
        WHERE d.revoked=0 AND d.tenant_id NOT IN ('','global','default')
        AND NOT EXISTS(SELECT 1 FROM control_knowledge_device_keys WHERE device_id=d.id)""")
        if sha(r[2].encode()) == scope]
    need(len(selected) == 1 and all(_digest(v) for v in selected[0][-2:]), 'NO_UNENROLLED_DEVICE')
    return selected[0]


def ticket(identity, expiry, nonce):
    body = 'MKE1:{}:{}:{}'.format(sha(identity[2].encode()), expiry, nonce)
    key = ':'.join(identity[-2:]).encode()
    return body + ':' + hmac.digest(key, body.encode(), 'sha256').hex()


def verify(a, state):
    proof = json.loads(read(a.proof, 60000))
    need(set(proof) == {'Chain', 'Proof'}, 'ENVELOPE')
    proof.update(Challenge=sha(state['ticket'].encode()), Signer=state['signer'], Version=state['version'])
    binary = a.verifier
    st = binary.lstat()
    need(binary.is_absolute() and binary.resolve(strict=True) == binary and stat.S_ISREG(st.st_mode)
         and st.st_uid in (0, os.geteuid()) and not st.st_mode & 0o022 and _digest(a.verifier_sha256), 'VERIFIER')
    check_hash(binary, a.verifier_sha256)
    r = subprocess.run([str(binary)], input=json.dumps(proof).encode(), timeout=30,
                       env={'PATH': '/usr/bin:/bin'}, stdout=subprocess.PIPE, check=True)
    result = json.loads(r.stdout)
    need(_digest(result['verdict']), 'NO_VERDICT')
    return base64.b64decode(result['spki'], validate=True), result['verdict']


def main():
    p = SafeParser()
    p.add_argument('--db', type=Path, required=True)
    p.add_argument('--sqlite-wheel-dir', type=Path, help='trusted unpacked, hash-verified pysqlite3-binary package; no system installs')
    commands = p.add_subparsers(dest='action', required=True)
    genesis = commands.add_parser('first-genesis')
    genesis.add_argument('--confirm-first-ever', action='store_true', required=True)
    begin = commands.add_parser('challenge')
    begin.add_argument('--device-sha256', required=True)
    begin.add_argument('--apk-signer-sha256', required=True)
    begin.add_argument('--version-code', type=int, required=True)
    begin.add_argument('--ticket', type=Path, required=True)
    commit = commands.add_parser('register')
    commit.add_argument('--proof', type=Path, required=True)
    commit.add_argument('--verifier', type=Path, required=True)
    commit.add_argument('--verifier-sha256', required=True)
    for sub in (genesis, commit):
        sub.add_argument('--snapshot', type=Path, required=True)
        sub.add_argument('--sha256', required=True)
    a = p.parse_args()
    global sqlite3
    if a.sqlite_wheel_dir:
        wheel = a.sqlite_wheel_dir
        wstat = wheel.lstat()
        need(wheel.is_absolute() and wheel.resolve(strict=True) == wheel
             and stat.S_ISDIR(wstat.st_mode), 'SQLITE_MODULE_PATH')
        if wstat.st_uid == 0:
            # Operator tooling installed from a pinned wheel: keep it immutable
            # to the service account, and refuse symlink or writable descendants.
            entries = list(wheel.rglob('*'))
            need(len(entries) <= 128, 'SQLITE_MODULE_PATH')
            for x in [wheel, *entries]:
                xs = x.lstat()
                need(xs.st_uid == 0 and not (xs.st_mode & 0o022)
                     and (stat.S_ISDIR(xs.st_mode) or stat.S_ISREG(xs.st_mode)), 'SQLITE_MODULE_PATH')
        else:
            private_dir(wheel)
        sys.path.insert(0,str(a.sqlite_wheel_dir))
        import pysqlite3 as sqlite3
        need(Path(sqlite3.__file__).resolve().is_relative_to(a.sqlite_wheel_dir), 'SQLITE_MODULE')
        sys.path.pop(0)
    need(sqlite3.sqlite_version_info >= (3,38,0), 'SQLITE_3_38_REQUIRED')
    os.umask(0o077)
    path = Path(os.environ['MIKA_KNOWLEDGE_WITNESS'])
    need(sys.platform.startswith('linux') and path.name == 'knowledge.head'
         and path.parent != a.db.parent and a.db.resolve(strict=True) == a.db
         and a.db.is_file() and a.db.stat().st_uid == os.geteuid(), 'PATH')
    private_dir(path.parent)
    pending = path.with_name('enrollment.pending')
    if a.action != 'challenge':
        need(a.snapshot.parent != path.parent, 'SEPARATE_BACKUP_ROOT')
        approved = trusted_snapshot(a)
    if a.action == 'register':
        state = json.loads(read(pending, 2048))
        need(int(time.time()) < state['expires'] <= int(time.time()) + 300, 'EXPIRED')
        key, verdict = verify(a, state)
    with closing(sqlite3.connect(a.db.as_uri()+'?mode=rw', uri=True, timeout=2)) as db:
        bind_witness(db, writer=a.action == 'register')
        db.execute('PRAGMA foreign_keys=ON')
        db.execute('BEGIN IMMEDIATE')
        head = check_db(db)
        if a.action == 'first-genesis':
            need(approved[0] == 0 and approved == head and not any(path.parent.iterdir()), 'NOT_FIRST')
            empty(db)
            # Source is approved historical snapshot, never the live database.
            create(path.with_name('first-enrollment.seal'), (a.sha256+'\n').encode())
            create(path, _line(*approved))
            require_witness(db)
            db.commit()
            print('FIRST_GENESIS_OK generation=0')
            return
        require_witness(db)
        now = int(time.time())
        if a.action == 'challenge':
            identity = binding(db, a.device_sha256)
            need(_digest(a.apk_signer_sha256) and a.version_code > 0 and a.ticket.parent != path.parent, 'APP')
            token = ticket(identity, now+300, secrets.token_hex(32))
            state = dict(scope=a.device_sha256, expires=now+300, ticket=token,
                         version=a.version_code, signer=a.apk_signer_sha256, generation=head[0])
            create(pending, json.dumps(state).encode())
            create(a.ticket, token.encode())
            print('CHALLENGE_READY ttl=300')
            return
        identity = binding(db, state['scope'])
        need(approved == head and state['generation'] == head[0] and now < state['expires']
             and hmac.compare_digest(ticket(identity, state['expires'], state['ticket'].split(':')[3]), state['ticket'])
             and state == json.loads(read(pending, 2048)), 'STALE')
        encoded = json.dumps(['mika/knowledge/binding/v1', *identity], separators=(',', ':')).encode()
        db.execute("""INSERT INTO control_knowledge_device_keys
          (tenant_id,user_id,device_id,key_id,spki_der,binding_hash,attestation_digest,key_policy,attested_at,expires_at)
          VALUES(?,?,?,?,?,?,?,'p256_hw_strong_biometric_per_use_v1',?,?)""",
          (*identity[:3], sha(key), key, sha(encoded), verdict, now, now+30*86400))
        require_witness(db)
        need(check_db(db)[0] == head[0]+1, 'ROTATION')
        db.commit()
        print('REGISTERED generation='+str(head[0]+1)+' consent_count_added=0')
        pending.unlink()
        a.proof.unlink()


if __name__ == '__main__':
    try:
        main()
    except Refused as e:
        sys.exit('BLOCKED: '+str(e))
    except Exception as e:
        sys.exit('BLOCKED: '+type(e).__name__)
