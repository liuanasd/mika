#!/usr/bin/env python3
"""Manual transactional promotion/rollback of typed Mika rules."""
import argparse
import time
import json
import os
from pathlib import Path
import sqlite3

LIVE_DB = Path('/mika-relay/data/control.db')
SCOPE = ('workflow_id', 'app_package', 'page_anchor')
KEYS = {'completion_specs': SCOPE,
        'error_taxonomy': SCOPE + ('error_code',),
        'exception_playbooks': SCOPE + ('exception_type',),
        'golden_trajectories': SCOPE}

def change(path, kind, command, rule_id=None, target=None, scope=None, version=None, force=False, tenant=None, task_key=None):
    path = path.resolve(strict=True)
    if not path.is_file():
        raise ValueError('not a database file')
    if path == LIVE_DB and os.geteuid() != path.stat().st_uid:
        raise ValueError('run production writes as the database service account')
    keys = KEYS[kind]
    db = sqlite3.connect(path.as_uri()+'?mode=rw', uri=True, timeout=5, isolation_level=None)
    db.row_factory = sqlite3.Row
    try:
        db.execute('PRAGMA busy_timeout=5000')
        if db.execute('PRAGMA journal_mode').fetchone()[0] != 'wal':
            raise ValueError('database must already use WAL')
        db.execute('PRAGMA synchronous=NORMAL')
        db.execute('PRAGMA temp_store=MEMORY')
        db.execute('BEGIN IMMEDIATE')
        cols = {row['name'] for row in db.execute('PRAGMA table_info('+kind+')')}
        scope_keys = tuple(keys)
        # Never retire active rules from another tenant/intent as a side
        # effect of reviewing one sourced row. Older pre-tenant schemas keep
        # their previous scope. A rollback of a generic MUST name the scope.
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
            if rec['workflow_id']=='general_explore' and (
                    kind!='golden_trajectories' or not rec['tenant_id'] or rec['tenant_id']=='global'
                    or not rec['task_key'] or not rec['page_anchor'].startswith(rec['app_package']+':id/')):
                raise ValueError('general approval requires a tenant-scoped real page anchor and task key')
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
        # Canary coexists with active. Only an active promotion (or rollback to
        # active) retires the previous active/canary pair in the same scope.
        if target == 'canary':
            retired = ('canary',)
        else:
            retired = ('active', 'canary')
        count = db.execute(f"UPDATE {kind} SET status='deprecated' WHERE {where} AND id<>? AND status IN (" +
                           ','.join('?' for _ in retired) + ')', (*scope, rec['id'], *retired)).rowcount
        now = int(time.time())
        db.execute(f'UPDATE {kind} SET status=?, approved_at=? WHERE id=?', (target, now, rec['id']))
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
    promote.add_argument('--to', dest='target', choices=('canary','active'),required=True)
    promote.add_argument('--force', action='store_true',
                         help='allow candidate->active skip of canary (manual only)')
    rewind = subs.add_parser('rollback')
    rewind.add_argument('--workflow', required=True)
    rewind.add_argument('--tenant', help='required for generic workflows; default global for legacy assets')
    rewind.add_argument('--task-key', help='exact generic intent key')
    rewind.add_argument('--app-package', required=True)
    rewind.add_argument('--page-anchor', required=True)
    rewind.add_argument('--rule-key', help='error_code or exception_type for those tables')
    rewind.add_argument('--version', required=True, type=int)
    a = parser.parse_args()
    try:
        if a.command == 'promote':
            result = change(a.db, a.table, a.command, a.id, a.target, force=a.force)
        else:
            if bool(a.rule_key) != (len(KEYS[a.table]) == 4) or a.version < 1:
                raise ValueError('invalid scope key or version')
            scope = (a.workflow,a.app_package,a.page_anchor) + ((a.rule_key,) if a.rule_key else ())
            result = change(a.db, a.table, a.command, scope=scope, version=a.version, tenant=a.tenant, task_key=a.task_key)
        print(json.dumps(result, sort_keys=True))
    except (ValueError, OSError, sqlite3.Error) as exc:
        parser.exit(1, 'operation refused: '+str(exc)+'\n')
if __name__ == '__main__':
    main()
