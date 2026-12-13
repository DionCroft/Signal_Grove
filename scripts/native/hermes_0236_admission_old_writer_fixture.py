"""Use actual fresh Python processes with new, old, and new native repositories."""
from __future__ import annotations

import json

from gateway.owner_identity import host_owner_subject
from persistence_assembly import open_persistence, profile_scope
from tests.fixtures.storage_seed import seed_session


def probe(home, mode):
    note = home.parent / 'compat-admission.json'
    with open_persistence(profile_scope(home=home)) as profile:
        principal_id = host_owner_subject()
        epoch = profile.runtime.begin_epoch(instance_id=mode)
        if mode == 'baseline':
            assert not hasattr(profile.admissions, 'activity_snapshot')
            seed_session(profile, 'older-schema-chat', 'test')
            original, created = profile.admissions.admit(
                epoch=epoch, principal_id=principal_id, session_id='older-schema-chat',
                request_id='legacy-input', payload={'text': 'fixture'}, intent='queue')
            assert created and original.status == 'queued'
            print('previous writer created an original profile and admission before migration')
        elif mode == 'seed':
            original = profile.admissions.find(principal_id=principal_id, session_id='older-schema-chat',
                                               request_id='legacy-input')
            assert original.status == 'queued'
            older, evidence = profile.admissions.activity_snapshot(
                principal_id=principal_id, session_id='older-schema-chat',
                admission_id=original.admission_id, request_id=None, after=0)
            assert older == original and not evidence
            seed_session(profile, 'rolling-back', 'test')
            receipt, created = profile.admissions.admit(
                epoch=epoch, principal_id=principal_id, session_id='rolling-back',
                request_id='shared-input', payload={'text': 'fixture'}, intent='queue')
            assert created
            snapshot, events = profile.admissions.activity_snapshot(
                principal_id=principal_id, session_id='rolling-back', admission_id=receipt.admission_id,
                request_id=None, after=0)
            assert snapshot == receipt
            assert [entry.kind for entry in events] == ['admitted']
            note.write_text(json.dumps({'admission_id': receipt.admission_id}), encoding='utf-8')
            print('new writer created a canonical admission and evidence row')
        elif mode == 'legacy':
            assert not hasattr(profile.admissions, 'activity_snapshot'), 'must use original repository'
            admission_id = json.loads(note.read_text(encoding='utf-8'))['admission_id']
            claim = profile.admissions.claim(epoch=epoch, session_id='rolling-back')
            assert claim.admission_id == admission_id
            receipt = profile.admissions.settle(epoch=epoch, admission_id=claim.admission_id,
                                               generation=claim.generation, outcome='completed')
            assert receipt.status == 'terminal'
            print('previous writer opened the extended schema and settled the original admission')
        else:
            assert mode == 'reopen'
            admission_id = json.loads(note.read_text(encoding='utf-8'))['admission_id']
            receipt = profile.admissions.get(admission_id=admission_id)
            assert receipt.status == 'terminal'
            snapshot, events = profile.admissions.activity_snapshot(
                principal_id=principal_id, session_id='rolling-back', admission_id=admission_id,
                request_id=None, after=0)
            assert snapshot == receipt
            assert [entry.event_id for entry in events] == [f'{admission_id}:1']
            print('new writer preserved the recorded row and left the older writer interval unasserted')
