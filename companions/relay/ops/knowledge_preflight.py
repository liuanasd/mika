#!/usr/bin/env python3
"""Read-only, local M4 trust/restore preflight against a consistent snapshot.

Needs an independently verified manifest and the surviving, separate witness.
Never opens a live WAL, registers a writer, enrolls a key, signs or restores.
A zero exit means only that the named structural checks are consistent.
"""
import argparse
import contextlib
import hashlib
import hmac
import json
import os
from pathlib import Path
import sqlite3
import stat
import sys
import time

if __package__:
    from .knowledge_witness import _absent, _digest, _id, bind_witness
else:
    from knowledge_witness import _absent, _digest, _id, bind_witness


class Refused(Exception):
    """Use only static, non-sensitive reason strings."""


class SafeParser(argparse.ArgumentParser):
    def error(self, message):
        self.exit(2, 'preflight blocked: invalid arguments; see --help\n')


def need(condition, code):
    if not condition:
        raise Refused(code)


def snapshot_info(path):
    # Immutable SQLite deliberately ignores WAL. Require a separate completed
    # backup, not a frozen-looking copy of control.db or any live sidecars.
    need(path.is_absolute() and path.resolve(strict=True) == path
         and path.name != 'control.db', 'SEPARATE_SNAPSHOT_REQUIRED')
    parent = path.parent.stat()
    st = path.lstat()
    need(stat.S_ISREG(st.st_mode) and st.st_nlink == 1 and st.st_size > 0
         and stat.S_IMODE(st.st_mode) in (0o400, 0o600)
         and parent.st_uid == st.st_uid == os.geteuid()
         and stat.S_IMODE(parent.st_mode) == 0o700, 'SNAPSHOT_PERMISSIONS')
    for suffix in ('-wal', '-shm', '-journal'):
        need(_absent(Path(str(path)+suffix)), 'SNAPSHOT_SIDECAR_PRESENT')
    return st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns, st.st_ctime_ns


def check_hash(path, expected):
    digest = hashlib.sha256()
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, 'rb') as stream:
        for block in iter(lambda: stream.read(128 * 1024), b''):
            digest.update(block)
    need(hmac.compare_digest(expected, digest.hexdigest()), 'SNAPSHOT_DIGEST_MISMATCH')


def device_ref(tenant, user, device):
    # Independently supplied opaque selector, never a credential. No reverse
    # lookup, listing or generation of values in this command's output.
    if (not all(_id(v) for v in (tenant, user, device)) or len(tenant) > 64
            or tenant in ('default', 'global')):
        return None
    value = '\x00'.join(('mika/knowledge/operator-scope/v1', tenant, user, device))
    return hashlib.sha256(value.encode('ascii')).hexdigest()


def check_schema(db):
    required = {
        'table': {'control_knowledge_' + t for t in (
            'head', 'device_keys', 'challenges', 'decision_acks', 'decisions',
            'consents', 'lineage', 'reviews', 'revocations', 'publications',
            'page_shapes', 'native_versions')} | {'control_v1_stop_keys'},
        'view': {'control_knowledge_' + v for v in (
            'issued_consent', 'current_consent', 'reviewable', 'eligible_reviews', 'live_reviews')},
        'trigger': {'knowledge_' + t for t in (
            'key_registration_guard', 'key_registration_head', 'key_independent',
            'key_no_replacement', 'key_immutable', 'key_revocation_final', 'key_no_delete',
            'key_device_rotation', 'key_tenant_rotation', 'key_forget_device', 'key_forget_user',
            'head_monotonic', 'head_guard', 'head_no_reset', 'head_no_delete',
            'decision_head', 'review_head', 'withdrawal_head', 'withdraw_key',
            'sequential_decision', 'cascade_withdrawal', 'erase_private_shape',
            'only_private_shape', 'ack_no_update', 'ack_no_delete', 'ack_no_replace',
            'invalidate_task', 'invalidate_claim', 'invalidate_route',
            'remove_claim', 'remove_task', 'remove_route')} | {'stop_key_unique'},
        'index': {'knowledge_one_live_device_key', 'one_unrevoked_stop_key'},
    }
    for table in ('consents', 'decisions', 'lineage', 'native_versions', 'publications',
                  'reviews', 'revocations'):
        for verb in ('UPDATE', 'DELETE'):
            required['trigger'].add(f'knowledge_immutable_{table}_{verb}')
    for table in ('control_candidates', 'golden_trajectories', 'error_taxonomy',
                  'exception_playbooks'):
        for suffix in ('insert', 'approve', 'publish_once', 'remove', 'stale', 'update'):
            required['trigger'].add(f'knowledge_{table}_{suffix}')
    for kind, names in required.items():
        for name in names:
            need(db.execute('SELECT 1 FROM sqlite_schema WHERE type=? AND name=? AND sql IS NOT NULL',
                            (kind, name)).fetchone(), 'AUTHORITY_SCHEMA_INCOMPLETE')
    # Presence is not a cryptographic schema attestation. A differently
    # sourced dump cannot replace an independently approved snapshot.
    need(not db.execute("""SELECT 1 FROM control_settings
        WHERE key='golden_fast_stack_enabled' AND lower(trim(value)) NOT IN ('0','false') LIMIT 1""").fetchone(),
         'FAST_STACK_CONFIG_NOT_OFF')


def check_head(db, args):
    rows = db.execute("""SELECT generation,frozen,mika_knowledge_match(generation,marker)
        FROM control_knowledge_head WHERE singleton=1""").fetchall()
    need(len(rows) == 1 and rows[0][1] == 0, 'KNOWLEDGE_FROZEN_OR_MISSING')
    need(rows[0][0] == args.generation, 'INDEPENDENT_GENERATION_MISMATCH')
    need(rows[0][2] == 1, 'INDEPENDENT_WITNESS_MISMATCH')
    tombstones, last = db.execute("""SELECT count(*),coalesce(max(revocation_epoch),0)
        FROM control_knowledge_revocations""").fetchone()
    need((tombstones, last) == (args.revocations, args.last_revocation_epoch),
         'INDEPENDENT_TOMBSTONE_MISMATCH')


def check_consistency(db, args):
    def reject_row(code, query):
        need(db.execute('SELECT 1 FROM ('+query+') LIMIT 1').fetchone() is None, code)

    reject_row('KEY_DOMAIN_COLLISION', """SELECT 1 FROM control_knowledge_device_keys k
        JOIN control_v1_stop_keys s ON s.key_id=k.key_id OR s.spki_der=k.spki_der
          OR s.attestation_digest=k.attestation_digest""")
    reject_row('UNBOUND_KNOWLEDGE_KEY', """SELECT 1 FROM control_knowledge_device_keys k
        LEFT JOIN control_devices d ON d.id=k.device_id AND d.tenant_id=k.tenant_id
            AND d.user_id=k.user_id AND d.revoked=0
        LEFT JOIN control_users u ON u.id=k.user_id AND u.tenant_id=k.tenant_id
        WHERE k.revoked_at IS NULL AND (u.id IS NULL OR d.id IS NULL OR k.attested_at>unixepoch()
            OR k.expires_at<=unixepoch() OR k.key_policy<>'p256_hw_strong_biometric_per_use_v1'
            OR mika_knowledge_key_ok(d.tenant_id,d.user_id,d.id,d.token_hash,d.fingerprint_hash,
                k.binding_hash,k.key_id,k.attestation_digest,k.spki_der) IS NOT 1)""")
    reject_row('ATTESTATION_REUSED', """SELECT 1 FROM control_knowledge_device_keys
        GROUP BY attestation_digest HAVING count(*)>1""")
    reject_row('ORPHAN_ACK', """SELECT 1 FROM control_knowledge_decision_acks a
        LEFT JOIN control_knowledge_decisions d ON d.decision_id=a.decision_id
        WHERE d.decision_id IS NULL OR d.task_id<>a.task_id OR d.key_id<>a.key_id
            OR d.epoch<>a.epoch OR d.purpose<>a.purpose OR (d.epoch=2 AND a.expires_at<>0)""")
    reject_row('ORPHAN_CONSENT', """SELECT 1 FROM control_knowledge_consents r
        LEFT JOIN control_knowledge_decisions d ON d.receipt_id=r.receipt_id AND d.choice='grant'
        LEFT JOIN control_knowledge_decision_acks a ON a.decision_id=d.decision_id
        LEFT JOIN control_knowledge_device_keys k ON k.key_id=d.key_id
        WHERE d.decision_id IS NULL OR d.task_id<>r.task_id OR d.purpose<>r.purpose OR d.epoch<>r.epoch
            OR r.issued_at<>d.decided_at OR r.expires_at<>a.expires_at OR r.expires_at>k.expires_at
            OR r.tenant_id<>k.tenant_id OR r.user_id<>k.user_id OR r.device_id<>k.device_id
            OR r.app_package<>'com.android.settings' OR r.expires_at>r.issued_at+604800""")
    reject_row('MISSING_WITHDRAWAL', """SELECT 1 FROM control_knowledge_decisions d
        JOIN control_knowledge_device_keys k ON k.key_id=d.key_id
        WHERE (d.choice='revoke' OR k.revoked_at IS NOT NULL)
        AND NOT EXISTS(SELECT 1 FROM control_knowledge_revocations r
            WHERE r.subject_type='consent' AND r.subject_id=d.receipt_id)""")
    reject_row('PAGE_PROJECTION_NOT_MINIMIZED', """SELECT 1 FROM control_knowledge_page_shapes p
        WHERE EXISTS(SELECT 1 FROM json_each(p.resource_ids) j
           WHERE j.type<>'text' OR length(j.value)<>64 OR j.value GLOB '*[^0-9a-f]*')
        OR NOT EXISTS(SELECT 1 FROM control_knowledge_consents c WHERE c.task_id=p.task_id
         AND c.purpose='private_reuse' AND c.expires_at>unixepoch()
         AND NOT EXISTS(SELECT 1 FROM control_knowledge_revocations r
            WHERE r.subject_type='consent' AND r.subject_id=c.receipt_id))""")
    reject_row('BROKEN_REVIEW_SCOPE', """SELECT 1 FROM control_knowledge_reviews a
        LEFT JOIN control_knowledge_lineage l ON l.candidate_id=a.candidate_id
        LEFT JOIN control_knowledge_consents k ON k.receipt_id=a.receipt_id
        LEFT JOIN control_knowledge_consents d ON d.receipt_id=l.receipt_id
        LEFT JOIN control_knowledge_publications p ON p.review_ref=a.review_ref
        WHERE k.receipt_id IS NULL OR d.receipt_id IS NULL OR p.review_ref IS NULL
         OR k.purpose<>'private_reuse' OR d.purpose<>'distill' OR k.task_id<>d.task_id
         OR k.device_id<>d.device_id OR k.user_id<>d.user_id OR k.tenant_id<>d.tenant_id
         OR k.app_version<>d.app_version OR a.expires_at>min(l.expires_at,k.expires_at,d.expires_at)""")
    if args.purpose == 'enrollment':
        db.create_function('selected_scope', 3, device_ref)
        n = db.execute("""SELECT count(*) FROM control_devices d
            JOIN control_users u ON d.user_id=u.id AND d.tenant_id=u.tenant_id
            WHERE d.revoked=0 AND selected_scope(d.tenant_id,d.user_id,d.id)=?
              AND NOT EXISTS(SELECT 1 FROM control_knowledge_device_keys k
                WHERE k.device_id=d.id AND k.revoked_at IS NULL)""", (args.device_ref,)).fetchone()[0]
        need(n == 1, 'ENROLLMENT_SCOPE_UNAVAILABLE')
    if args.generation == 0:
        for table in ('device_keys', 'challenges', 'decision_acks', 'decisions', 'consents',
                      'lineage', 'reviews', 'publications', 'revocations', 'native_versions', 'page_shapes'):
            reject_row('NONEMPTY_INITIAL_AUTHORITY', 'SELECT 1 FROM control_knowledge_' + table)


def inspect(args):
    need(sys.platform.startswith('linux') and sqlite3.sqlite_version_info >= (3, 38, 0),
         'LINUX_SQLITE_REQUIRED')
    need(_digest(args.sha256) and 0 <= args.generation <= 9007199254740991
         and 0 <= args.revocations <= args.last_revocation_epoch
         and ((args.purpose == 'enrollment' and _digest(args.device_ref))
              or (args.purpose == 'restore' and args.device_ref is None)), 'INDEPENDENT_MANIFEST_REQUIRED')
    path = args.snapshot
    before = snapshot_info(path)
    witness = Path(os.environ.get('MIKA_KNOWLEDGE_WITNESS', ''))
    need(witness.is_absolute() and witness.name == 'knowledge.head'
         and path.parent != witness.parent and witness.parent not in path.parents
         and path.parent not in witness.parents, 'WITNESS_DOMAIN_NOT_SEPARATE')
    check_hash(path, args.sha256)
    need(before == snapshot_info(path), 'SNAPSHOT_CHANGED')
    uri = path.as_uri()+'?mode=ro&immutable=1'
    with contextlib.closing(sqlite3.connect(uri, uri=True, isolation_level=None, timeout=1)) as db:
        db.execute('PRAGMA query_only=ON')
        db.execute('PRAGMA temp_store=MEMORY')
        db.execute('PRAGMA cache_size=-1024')
        db.execute('PRAGMA mmap_size=0')
        db.execute('PRAGMA hard_heap_limit=16777216')
        deadline = time.monotonic()+45
        db.set_progress_handler(lambda: int(time.monotonic() > deadline), 5000)
        bind_witness(db, writer=False)
        db.execute('BEGIN')
        need(db.execute('PRAGMA quick_check(1)').fetchone() == ('ok',), 'INTEGRITY_FAILURE')
        need(db.execute('PRAGMA foreign_key_check').fetchone() is None, 'FOREIGN_KEY_FAILURE')
        check_schema(db)
        check_head(db, args)
        check_consistency(db, args)
        need(before == snapshot_info(path), 'SNAPSHOT_CHANGED')
        check_head(db, args)
        db.rollback()


def main():
    p = SafeParser(description=__doc__, allow_abbrev=False)
    p.add_argument('--snapshot', required=True, type=Path)
    p.add_argument('--sha256', required=True)
    p.add_argument('--generation', required=True, type=int)
    p.add_argument('--revocations', required=True, type=int)
    p.add_argument('--last-revocation-epoch', required=True, type=int)
    p.add_argument('--purpose', required=True, choices=('restore','enrollment'))
    p.add_argument('--device-ref')
    args = p.parse_args()
    output = {'operation':'read_only', 'purpose':args.purpose, 'activation_authorized':False,
              'attestation':'NOT_VERIFIED', 'functional_acceptance':'NOT_RUN'}
    try:
        inspect(args)
    except Refused as exc:
        output.update(state='BLOCKED', reason=str(exc))
    except (OSError, RuntimeError, ValueError, OverflowError, MemoryError, sqlite3.Error):
        output.update(state='BLOCKED', reason='UNAVAILABLE_OR_RESOURCE_LIMIT')
    else:
        output.update(state='SNAPSHOT_CHECKS_ONLY', independent_approval='REQUIRED')
    print(json.dumps(output, separators=(',',':'), sort_keys=True))
    return 0 if output['state'] == 'SNAPSHOT_CHECKS_ONLY' else 2


if __name__ == '__main__':
    sys.exit(main())
