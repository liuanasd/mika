"""Private advice only. This utility consumes receipts, never creates consent."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3
if __package__:
    from .knowledge_witness import bind_witness, require_witness
else:
    from knowledge_witness import bind_witness, require_witness


def authorize(db, kind, row, target, review_ref, now):
    """Inside the caller's BEGIN IMMEDIATE; rollback undoes a refused review."""
    if (not db.in_transaction or not re.fullmatch(r'[0-9a-f]{64}', review_ref or '')
            or review_ref == '0'*64):
        raise ValueError('a distinct, opaque manual review receipt is required')
    require_witness(db)
    required = {
        'control_candidates': {'general_avoidance'},
        'golden_trajectories': {'workflow_proposal', 'trajectory_fragment'},
        'error_taxonomy': {'l2_rule'},
        'exception_playbooks': {'l2_rule'},
    }
    if kind not in required or target not in ('canary', 'active'):
        raise ValueError('archive is not a publishable hint')
    direct = kind == 'control_candidates'
    source = row['id'] if direct else row['source_cand_id']
    version = row['base_version'] if direct else row['version']
    bound = db.execute("""
        SELECT a.*,p.payload,f.report FROM control_knowledge_reviewable a
        JOIN control_candidates p ON p.id=a.candidate_id
        JOIN control_feedback f ON f.task_id=a.source_task
        WHERE a.candidate_id=? AND a.tenant_id=? AND a.app_package=? AND a.workflow_id=?
          AND a.task_key=? AND a.created_at<=? AND a.expires_at>?""",
        (source, row['tenant_id'], row['app_package'], row['workflow_id'],
         row['task_key'] if 'task_key' in row.keys() else '', now, now)).fetchone()
    if (not bound or bound['kind'] not in required[kind]
            or hashlib.sha256(bound['payload'].encode()).hexdigest() != bound['candidate_hash']
            or hashlib.sha256(bound['report'].encode()).hexdigest() != bound['report_hash']):
        raise ValueError('source unavailable, expired, revoked or not sufficiently evidenced')
    if row['page_anchor'] != bound['page_anchor']:
        if (kind == 'golden_trajectories' and bound['kind'] == 'workflow_proposal'
                and row['page_anchor'] == 'entry:plan-v2/' + row['app_package']):
            body = json.loads(row['trajectory_json'])
            if (body.get('protocol') != 'native_plan_v2' or body.get('candidate_hash') != bound['candidate_hash']
                    or body.get('entry_anchor') != row['page_anchor']
                    or body.get('verified_result_anchor') != bound['page_anchor']
                    or not db.execute("""SELECT 1 FROM control_plan_learning_reviewable
                        WHERE candidate_id=? AND tenant_id=? AND task_key=? AND receipt_id=?""",
                        (source,row['tenant_id'],row['task_key'],bound['receipt_id'])).fetchone()):
                raise ValueError('plan entry requires a verified signed source')
        elif (kind != 'golden_trajectories' or bound['kind'] != 'workflow_proposal'
                or row['page_anchor'] != 'entry:com.wangzan101.mika/dashboard_v1'
                or json.loads(row['trajectory_json']).get('verified_result_anchor') != bound['page_anchor']):
            raise ValueError('page source mismatch')
    # A review cannot grant a new purpose, extend the original consent, or
    # reset the clock on pre-migration evidence. Rollback also needs a review.
    db.execute("""INSERT INTO control_knowledge_reviews
        (review_ref,asset_type,asset_id,asset_version,candidate_id,receipt_id,stage,reviewed_at,expires_at)
        VALUES(?,?,?,?,?,?,?,?,?)""",
        (review_ref, kind, row['id'], version, source, bound['receipt_id'], target,
         now, min(now + 7*86400, bound['expires_at'])))


def revoke(path, tenant, subject_type, subject_id):
    """Revoke all derivatives of a source or a purpose receipt. No re-enable."""
    path = path.resolve(strict=True)
    if not path.is_file() or (hasattr(os, 'geteuid') and os.geteuid() != path.stat().st_uid):
        raise ValueError('run as the database owner')
    if not tenant or tenant == 'global':
        raise ValueError('a private tenant is required')
    db = sqlite3.connect(path.as_uri()+'?mode=rw', uri=True, timeout=5, isolation_level=None)
    try:
        bind_witness(db, writer=True)
        if db.execute('PRAGMA journal_mode').fetchone()[0] != 'wal':
            raise ValueError('database must already use WAL')
        db.execute('BEGIN IMMEDIATE')
        require_witness(db)
        if subject_type == 'candidate':
            q = 'SELECT 1 FROM control_candidates WHERE id=? AND tenant_id=?'
        elif subject_type == 'consent':
            q = 'SELECT 1 FROM control_knowledge_consents WHERE receipt_id=? AND tenant_id=?'
        else:
            raise ValueError('invalid subject')
        if not db.execute(q, (subject_id, tenant)).fetchone():
            raise ValueError('subject unavailable in this tenant')
        db.execute("""INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
            VALUES(?,?,'operator') ON CONFLICT(subject_type,subject_id) DO NOTHING""",
            (subject_type, subject_id))
        epoch = db.execute("""SELECT revocation_epoch FROM control_knowledge_revocations
            WHERE subject_type=? AND subject_id=?""", (subject_type, subject_id)).fetchone()[0]
        require_witness(db)
        db.commit()
        return {'subject_type': subject_type, 'revocation_epoch': epoch, 'effective': 'revoked'}
    finally:
        db.close()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description='Permanently revoke a private source or permission')
    parser.add_argument('--db', type=Path, required=True)
    parser.add_argument('--tenant', required=True)
    parser.add_argument('--revoke', choices=('candidate','consent'), required=True)
    parser.add_argument('--id', required=True)
    args = parser.parse_args()
    try:
        print(json.dumps(revoke(args.db, args.tenant, args.revoke, args.id), sort_keys=True))
    except (OSError, ValueError, sqlite3.Error):
        parser.exit(1, 'revocation refused or not persisted\n')
