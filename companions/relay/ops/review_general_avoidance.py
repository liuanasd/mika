#!/usr/bin/env python3
"""Manually approve ONE non-executable avoidance hint after reviewing its task.
No planner/worker code calls this tool. It cannot approve a workflow, golden
trace, or task in another tenant; it does not publish any contract.
"""
import argparse
import json
import os
import sqlite3
import time
from pathlib import Path
if __package__:
    from .knowledge_review import authorize, bind_witness, require_witness
else:
    from knowledge_review import authorize, bind_witness, require_witness


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--db', type=Path, required=True)
    p.add_argument('--id', required=True)
    p.add_argument('--tenant', required=True)
    p.add_argument('--task-key', required=True)
    p.add_argument('--page-anchor', required=True)
    p.add_argument('--approve', action='store_true', required=True)
    p.add_argument('--review-ref', required=True, help='opaque 64-hex manual review receipt ID')
    a = p.parse_args()
    if not a.tenant or a.tenant == 'global' or not a.task_key or ':id/' not in a.page_anchor:
        p.error('explicit tenant, task key and fully qualified page anchor required')
    path = a.db.resolve(strict=True)
    if not path.is_file() or (hasattr(os, 'geteuid') and os.geteuid() != path.stat().st_uid):
        p.error('run as the database service account')
    db = sqlite3.connect(path.as_uri()+'?mode=rw', uri=True, isolation_level=None)
    db.row_factory = sqlite3.Row
    try:
        bind_witness(db, writer=True)
        db.execute('PRAGMA busy_timeout=5000')
        if db.execute('PRAGMA journal_mode').fetchone()[0] != 'wal':
            p.error('database must already use WAL')
        db.execute('BEGIN IMMEDIATE')
        source = db.execute("""SELECT * FROM control_candidates
            WHERE id=? AND tenant_id=? AND task_key=? AND page_anchor=? AND kind='general_avoidance'
            AND workflow_id='general_explore' AND status='candidate' AND approved_at IS NULL""",
            (a.id, a.tenant, a.task_key, a.page_anchor)).fetchone()
        if source is None:
            raise ValueError('unavailable source')
        now = int(time.time())
        authorize(db, 'control_candidates', source, 'active', a.review_ref, now)
        row = db.execute("""UPDATE control_candidates SET status='active',approved_at=?
          WHERE workflow_id='general_explore' AND kind='general_avoidance' AND id=? AND tenant_id=?
          AND task_key=? AND page_anchor=? AND substr(page_anchor,1,length(app_package)+4)=app_package||':id/'
          AND status='candidate' AND approved_at IS NULL""", (now,a.id,a.tenant,a.task_key,a.page_anchor))
        if row.rowcount != 1:
            raise ValueError('candidate not found in exact scope or already reviewed')
        require_witness(db)
        db.commit()
        print(json.dumps({'id':a.id,'status':'active','review':'manual'}, sort_keys=True))
    except (ValueError, sqlite3.Error):
        p.error('private approval refused or not persisted')
    finally:
        db.close()


if __name__ == '__main__':
    main()
