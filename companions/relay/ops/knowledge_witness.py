"""Offline operators share Relay's protected, never auto-created knowledge head.

No command line, enrollment, grant issuer, recovery/reset or data export. The
marker is never printed. Register mutation callbacks only on trusted owner DBs.
"""
import os
from pathlib import Path
import re
import stat
import sys


def _line(n, marker):
    if (not isinstance(n, int) or not 0 <= n <= 9007199254740991
            or not isinstance(marker, str) or not re.fullmatch('[0-9a-f]{64}', marker)):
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
    with path.open('rb') as f:
        return os.path.samestat(info, os.fstat(f.fileno())) and f.read(97) == _line(n, marker)


def bind_witness(db, *, writer=False):
    path = Path(os.environ.get('MIKA_KNOWLEDGE_WITNESS', ''))
    tmp = path.with_name('knowledge.head.next') if path.name == 'knowledge.head' else None

    def current(n, marker):
        try:
            return int(tmp is not None and not os.path.lexists(tmp) and _same(path, n, marker))
        except (OSError, RuntimeError, ValueError):
            return 0

    def advance(n, marker, new):
        try:
            if not writer or not current(n, marker) or new == marker:
                return 0
            line = _line(n + 1, new)
            fd = os.open(tmp, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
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
            return 1
        except (OSError, RuntimeError, ValueError):
            # An interrupted write leaves the crash fence in place.
            return 0

    db.create_function('mika_knowledge_match', 2, current)
    if writer:
        db.create_function('mika_knowledge_rotate', 3, advance)


def require_witness(db):
    if not db.in_transaction or not db.execute("""
        SELECT 1 FROM control_knowledge_head WHERE singleton=1 AND frozen=0
        AND mika_knowledge_match(generation,marker)=1""").fetchone():
        raise ValueError('knowledge authority unavailable; do not reset the external head')
