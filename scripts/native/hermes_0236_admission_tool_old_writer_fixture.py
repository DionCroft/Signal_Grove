"""Exercise an actual v4 rollback onto a DB with recorded tool steps."""
from __future__ import annotations

import json
from uuid import uuid4

from gateway.owner_identity import host_owner_subject
from persistence_assembly import open_persistence, profile_scope
from tests.fixtures.storage_seed import seed_session


def probe(home, mode):
    note = home.parent / 'rollback-admission.json'
    with open_persistence(profile_scope(home=home)) as db:
        owner = host_owner_subject()
        session_id = 'rollback-chat'
        if mode == 'seed':
            epoch = db.runtime.begin_epoch(instance_id='first-owner')
            seed_session(db, session_id, 'test')
            original, _ = db.admissions.admit(
                epoch=epoch, principal_id=owner, session_id=session_id, request_id='rollback-input',
                payload={'text': 'fixture'}, intent='queue')
            claim = db.admissions.claim(epoch=epoch, session_id=session_id)
            assert claim.admission_id == original.admission_id
            correlation = uuid4().hex
            for kind in ('tool_started', 'tool_completed'):
                db.admissions.record_tool_activity(
                    session_id=session_id, admission_id=original.admission_id, epoch=epoch,
                    generation=claim.generation, tool='read_file', kind=kind, step_id=correlation)
            note.write_text(json.dumps({
                'admission_id': original.admission_id, 'epoch': epoch, 'generation': claim.generation,
                'correlation': correlation,
            }), encoding='utf-8')
            print('v2 writer recorded one safe matched step in the current claim')
        elif mode == 'legacy':
            assert not hasattr(db.admissions, 'activity_snapshot_v2')
            state = json.loads(note.read_text(encoding='utf-8'))
            old_epoch = state['epoch']
            new_epoch = db.runtime.begin_epoch(instance_id='v4-rollback-owner')
            assert new_epoch > old_epoch and db.admissions.recover(epoch=new_epoch) == 1
            receipt = db.admissions.get(admission_id=state['admission_id'])
            assert receipt.status == 'unknown'
            print('v4 rollback writer recovered the exact claim as unknown on the extended schema')
        else:
            assert mode == 'reopen'
            state = json.loads(note.read_text(encoding='utf-8'))
            args = dict(principal_id=owner, session_id=session_id, admission_id=state['admission_id'],
                        request_id=None, after=0)
            receipt, evidence = db.admissions.activity_snapshot_v2(**args)
            old_receipt, prior_evidence = db.admissions.activity_snapshot(**args)
            assert receipt == old_receipt and receipt.status == 'unknown'
            assert [e.kind for e in evidence] == ['admitted', 'claimed', 'tool_started', 'tool_completed', 'unknown']
            assert [e.sequence for e in evidence] == [128, 256, 257, 258, 384]
            assert [e.kind for e in prior_evidence] == ['admitted', 'claimed', 'unknown']
            assert [e.sequence for e in prior_evidence] == [1, 2, 3]
            assert evidence[2].step_id == evidence[3].step_id == state['correlation']
            print('v2 reopened with original tool IDs and one shared order across the v4 writer')
