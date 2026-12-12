#!/usr/bin/env python3
"""Manual transactional promotion/rollback of typed Mika rules."""
import argparse
import time
import json
import os
from pathlib import Path
import sqlite3
if __package__:
    from .knowledge_review import authorize, bind_witness, require_witness
else:
    from knowledge_review import authorize, bind_witness, require_witness

LIVE_DB = Path('/mika-relay/data/control.db')
SCOPE = ('workflow_id', 'app_package', 'page_anchor')
KEYS = {'completion_specs': SCOPE,
        'error_taxonomy': SCOPE + ('error_code',),
        'exception_playbooks': SCOPE + ('exception_type',),
        'golden_trajectories': SCOPE}

DASHBOARD_ENTRY = 'entry:com.wangzan101.mika/dashboard_v1'

def validate_general_review(db, kind, rec):
    if rec['workflow_id'] != 'general_explore':
        return
    if kind != 'golden_trajectories' or not rec['tenant_id'] or rec['tenant_id'] == 'global' or not rec['task_key']:
        raise ValueError('general approval requires exact tenant and intent scope')
    if rec['page_anchor'] == 'entry:plan-v2/' + rec['app_package']:
        src = db.execute("""SELECT page_anchor,candidate_hash FROM control_plan_learning_reviewable
            WHERE candidate_id=? AND tenant_id=? AND task_key=? AND app_package=?
            AND kind='workflow_proposal'""",
            (rec['source_cand_id'], rec['tenant_id'], rec['task_key'], rec['app_package'])).fetchone()
        body = json.loads(rec['trajectory_json'])
        if (not src or body.get('protocol') != 'native_plan_v2' or src[0] != body.get('verified_result_anchor')
                or body.get('entry_anchor') != rec['page_anchor'] or body.get('candidate_hash') != src[1]):
            raise ValueError('plan review requires a live source, signed app and matching evidence')
    elif rec['page_anchor'] == DASHBOARD_ENTRY:
        # A dashboard key is not an Android resource. An actual authenticated
        # source dispatch and verified terminal resource are BOTH required.
        src = db.execute("""SELECT p.page_anchor FROM control_candidates p
            JOIN control_general_dispatch_entries d ON d.task_id=p.source_task AND d.tenant_id=p.tenant_id
              AND d.task_key=p.task_key AND d.app_package=p.app_package
            JOIN control_tasks t ON t.id=d.task_id AND t.tenant_id=d.tenant_id AND t.workflow_id=p.workflow_id
            JOIN control_general_routes r ON r.task_id=d.task_id AND r.task_key=d.task_key AND r.app_package=d.app_package
            WHERE p.id=? AND p.workflow_id='general_explore' AND p.kind='workflow_proposal' AND p.status NOT IN ('deprecated','stale')
            AND p.tenant_id=? AND p.task_key=? AND p.app_package=? AND d.entry_anchor=?
            AND t.status='VERIFIED_DONE'""",
            (rec['source_cand_id'], rec['tenant_id'], rec['task_key'], rec['app_package'], DASHBOARD_ENTRY)).fetchone()
        body = json.loads(rec['trajectory_json'])
        if not src or not src[0].startswith(rec['app_package']+':id/') or src[0] != body.get('verified_result_anchor'):
            raise ValueError('entry approval requires the original verified dispatch, package and result anchor')
    elif not rec['page_anchor'].startswith(rec['app_package']+':id/'):
        raise ValueError('general approval requires a real scoped page anchor')

def change(path, kind, command, rule_id=None, target=None, scope=None, version=None, force=False, tenant=None, task_key=None, no_retire=False, review_ref=None):
    path = path.resolve(strict=True)
    if not path.is_file():
        raise ValueError('not a database file')
    if hasattr(os, 'geteuid') and os.geteuid() != path.stat().st_uid:
        raise ValueError('run writes as the database service account')
    if not tenant or tenant == 'global':
        raise ValueError('private review requires an explicit tenant')
    keys = KEYS[kind]
    db = sqlite3.connect(path.as_uri()+'?mode=rw', uri=True, timeout=5, isolation_level=None)
    db.row_factory = sqlite3.Row
    try:
        bind_witness(db, writer=True)
        db.execute('PRAGMA busy_timeout=5000')
        if db.execute('PRAGMA journal_mode').fetchone()[0] != 'wal':
            raise ValueError('database must already use WAL')
        db.execute('PRAGMA synchronous=NORMAL')
        db.execute('PRAGMA temp_store=MEMORY')
        db.execute('BEGIN IMMEDIATE')
        cols = {row['name'] for row in db.execute('PRAGMA table_info('+kind+')')}
        scope_keys = tuple(keys)
        # Old, unsealed snapshots have no authority to publish.
        if 'tenant_id' not in cols:
            raise ValueError('current private knowledge schema required')
        if 'tenant_id' in cols:
            scope_keys += ('tenant_id',)
        if 'task_key' in cols:
            scope_keys += ('task_key',)
        where = ' AND '.join(k+'=?' for k in scope_keys)
        if command == 'promote':
            rec = db.execute(f'SELECT * FROM {kind} WHERE id=?', (rule_id,)).fetchone()
            if rec is None:
                raise ValueError('invalid source rule or status')
            # Strong state machine: candidate -> canary -> active.
            # Skipping canary requires an explicit --force (still never auto).
            if target == 'canary':
                allowed = {'candidate'}
            elif target == 'active':
                allowed = {'canary'} if not force else {'candidate', 'canary'}
            else:
                raise ValueError('invalid target status')
            if rec['status'] not in allowed:
                if target == 'active' and rec['status'] == 'candidate' and not force:
                    raise ValueError('candidate cannot promote to active without canary; pass --force to override')
                raise ValueError('invalid source rule or status')
            scope = tuple(rec[k] for k in scope_keys)

        else:
            if len(scope) != len(keys) or any(not value for value in scope):
                raise ValueError('supply every logical scope field')
            if scope[0]=='general_explore' and (not tenant or tenant=='global' or not task_key):
                raise ValueError('generic rollback requires --tenant and --task-key')
            if len(scope) == 4 and not scope[3]:
                raise ValueError('supply rule key')
            if 'tenant_id' in cols:
                scope += (tenant or 'global',)
            if 'task_key' in cols:
                scope += (task_key or '',)
            rec = db.execute(f'SELECT * FROM {kind} WHERE {where} AND version=?',
                             (*scope, version)).fetchone()
            if rec is None or rec['status'] not in {'active', 'deprecated'}:
                raise ValueError('only an active or deprecated version within the same scope may be restored')
            target = 'active'
        if rec['tenant_id'] != tenant or ('task_key' in cols and rec['task_key'] != (task_key or '')):
            raise ValueError('review does not bind the exact tenant and task key')
        validate_general_review(db, kind, rec)
        now = int(time.time())
        # Canary coexists with active. Only an active promotion (or rollback to
        # active) retires the previous active/canary pair in the same scope.
        if target == 'canary':
            retired = ('canary',)
        else:
            retired = ('active', 'canary')
        count = db.execute(f"UPDATE {kind} SET status='deprecated' WHERE {where} AND id<>? AND status IN (" +
                           ','.join('?' for _ in retired) + ')', (*scope, rec['id'], *retired)).rowcount
        if no_retire and count:
            raise ValueError('another approved/canary would be retired; transaction rolled back')
        authorize(db, kind, rec, target, review_ref, now)
        if db.execute(f'UPDATE {kind} SET status=?, approved_at=? WHERE id=?', (target, now, rec['id'])).rowcount != 1:
            raise ValueError('exactly one reviewed publication required')
        require_witness(db)
        db.execute('COMMIT')
        return {'table':kind, 'id':rec['id'], 'version':rec['version'], 'status':target, 'retired':count}
    finally:
        db.close()

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--db', type=Path, default=LIVE_DB)
    parser.add_argument('--table', choices=KEYS, required=True)
    subs = parser.add_subparsers(dest='command', required=True)
    promote = subs.add_parser('promote')
    promote.add_argument('--id', required=True)
    promote.add_argument('--tenant', required=True)
    promote.add_argument('--task-key', help='exact generic intent key')
    promote.add_argument('--review-ref', required=True, help='opaque 64-hex manual review receipt ID')
    promote.add_argument('--to', dest='target', choices=('canary','active'),required=True)
    promote.add_argument('--no-retire', action='store_true', help='refuse the entire transaction if any existing rule would be changed')
    promote.add_argument('--force', action='store_true',
                         help='allow candidate->active skip of canary (manual only)')
    rewind = subs.add_parser('rollback')
    rewind.add_argument('--workflow', required=True)
    rewind.add_argument('--tenant', required=True)
    rewind.add_argument('--review-ref', required=True, help='new opaque 64-hex manual review receipt ID')
    rewind.add_argument('--task-key', help='exact generic intent key')
    rewind.add_argument('--app-package', required=True)
    rewind.add_argument('--page-anchor', required=True)
    rewind.add_argument('--rule-key', help='error_code or exception_type for those tables')
    rewind.add_argument('--version', required=True, type=int)
    a = parser.parse_args()
    try:
        if a.command == 'promote':
            result = change(a.db, a.table, a.command, a.id, a.target, force=a.force, no_retire=a.no_retire,
                            tenant=a.tenant, task_key=a.task_key, review_ref=a.review_ref)
        else:
            if bool(a.rule_key) != (len(KEYS[a.table]) == 4) or a.version < 1:
                raise ValueError('invalid scope key or version')
            scope = (a.workflow,a.app_package,a.page_anchor) + ((a.rule_key,) if a.rule_key else ())
            result = change(a.db, a.table, a.command, scope=scope, version=a.version, tenant=a.tenant,
                            task_key=a.task_key, review_ref=a.review_ref)
        print(json.dumps(result, sort_keys=True))
    except (ValueError, OSError, sqlite3.Error) as exc:
        parser.exit(1, 'operation refused: '+str(exc)+'\n')
if __name__ == '__main__':
    main()
