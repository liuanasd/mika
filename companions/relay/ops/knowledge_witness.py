"""Offline operators share Relay's protected, never auto-created knowledge head.

No command line, enrollment, grant issuer, recovery/reset or data export. The
marker is never printed. Register mutation callbacks only on trusted owner DBs.
"""
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import stat
import sys


def _digest(s):
    return isinstance(s,str) and s != '0'*64 and re.fullmatch('[0-9a-f]{64}',s) is not None


def _id(s):
    return isinstance(s,str) and re.fullmatch('[A-Za-z0-9_-]{1,80}',s) is not None


def _member(task, step, resource):
    if not (_id(task) and _id(step) and isinstance(resource,str)
            and re.fullmatch(r'com\.android\.settings:id/[a-z][a-z0-9_]{0,63}',resource)
            and not re.search(r'account|imei|meid|serial|ssid|address|credential|phone_number|identity|auth|captcha|privacy|user_name|username|password|passcode|carrier|payment|wallet|android_id|fingerprint|contact',resource)):
        return None
    msg = '\x00'.join(('mika/knowledge/member/v2',task,step,resource))
    return hashlib.sha256(msg.encode('ascii')).hexdigest()


def _key_ok(tenant, user, device, token_hash, fp_hash, binding, key, verdict, der):
    # Reject stale identity/binding or mixed snapshots. Do not return any
    # verifier material. This is not an attestation or signature verifier.
    # The authenticated Relay independently parses the full P-256 point.
    if (not all(_id(v) for v in (tenant,user,device)) or len(tenant)>64
            or tenant in ('global','default')
            or not all(_digest(v) for v in (token_hash,fp_hash,binding,key,verdict))
            or not isinstance(der,bytes) or len(der)!=91
            or not der.startswith(bytes.fromhex('3059301306072a8648ce3d020106082a8648ce3d03010703420004'))):
        return 0
    body = json.dumps(['mika/knowledge/binding/v1',tenant,user,device,token_hash,fp_hash],
                      separators=(',',':')).encode('ascii')
    return int(hmac.compare_digest(hashlib.sha256(body).hexdigest(),binding)
               and hmac.compare_digest(hashlib.sha256(der).hexdigest(),key))


def _line(n, marker):
    if (not isinstance(n, int) or not 0 <= n <= 9007199254740991
            or not _digest(marker)):
        raise ValueError('invalid knowledge head')
    return f'MKW1 {n} {marker}\n'.encode('ascii')


def _same(path, n, marker):
    if (not sys.platform.startswith('linux') or not path.is_absolute()
            or path.name != 'knowledge.head' or path.resolve(strict=True) != path):
        return False
    parent = path.parent.stat()
    info = path.lstat()
    if (not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_size > 96
            or parent.st_uid != os.geteuid() or info.st_uid != os.geteuid()
            or stat.S_IMODE(parent.st_mode) != 0o700 or stat.S_IMODE(info.st_mode) != 0o600):
        return False
    fd = os.open(path,os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd,'rb') as f:
        opened = os.fstat(f.fileno())
        return (os.path.samestat(info,opened) and opened.st_nlink==1
                and opened.st_uid==os.geteuid() and stat.S_IMODE(opened.st_mode)==0o600
                and hmac.compare_digest(f.read(97),_line(n,marker))
                and os.path.samestat(info,path.lstat()) and os.path.samestat(parent,path.parent.stat()))


def _absent(path):
    # os.path.lexists also returns False on permission errors. Only a
    # definite ENOENT is acceptable for the interrupted-write fence.
    try:
        path.lstat()
    except FileNotFoundError:
        return True
    return False


def bind_witness(db, *, writer=False):
    raw = os.environ.get('MIKA_KNOWLEDGE_WITNESS', '')
    path = Path(raw)
    tmp = path.with_name('knowledge.head.next') if path.name == 'knowledge.head' and str(path)==raw else None

    def current(n, marker):
        try:
            return int(tmp is not None and _absent(tmp) and _same(path,n,marker) and _absent(tmp))
        except (OSError, RuntimeError, ValueError):
            return 0

    def advance(n, marker, new):
        try:
            if not writer or not current(n, marker) or new == marker:
                return 0
            line = _line(n + 1, new)
            fd = os.open(tmp, os.O_CREAT | os.O_EXCL | os.O_WRONLY | os.O_NOFOLLOW, 0o600)
            with os.fdopen(fd, 'wb') as f:
                if not _same(path, n, marker):
                    return 0
                f.write(line)
                f.flush()
                os.fsync(f.fileno())
            os.replace(tmp, path)
            directory = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
            try:
                os.fsync(directory)
            finally:
                os.close(directory)
            return current(n+1,new)
        except (OSError, RuntimeError, ValueError):
            # An interrupted write leaves the crash fence in place.
            return 0

    db.create_function('mika_knowledge_match', 2, current)
    db.create_function('mika_knowledge_member', 3, _member)
    db.create_function('mika_knowledge_key_ok', 9, _key_ok)
    if writer:
        db.create_function('mika_knowledge_rotate', 3, advance)


def require_witness(db):
    if not db.in_transaction or not db.execute("""
        SELECT 1 FROM control_knowledge_head WHERE singleton=1 AND frozen=0
        AND mika_knowledge_match(generation,marker)=1""").fetchone():
        raise ValueError('knowledge authority unavailable; do not reset the external head')
