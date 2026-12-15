"""Opt-in terminal observation contract on a synthetic 0.23.6 owner and real SQLite."""
import asyncio
from dataclasses import asdict
from threading import Event

import pytest

from gateway.session_activity_facts import attest_activity
from gateway.session_authority import LiveSession, SessionAuthority, admission_row
from gateway.session_controls import AuthorityConnection
from gateway.session_results import prepare_result
from persistence.authority.activity_facts import STORED, WITNESS
from persistence.authority.admissions import CapturedResult
from persistence_assembly import open_persistence, profile_scope
from tests.fixtures.storage_holder import raw_holder
from tests.gateway.test_prompt_queued_controls import _call, _connection
from tests.gateway.test_session_authority_cancel_settlement import REF, _authority


METHOD = 'prompt.activity.facts'
MODEL = {'reported_model': 'Fixture-3.1-7B_Q4', 'inference_endpoint': 'spark'}
RESEARCH = {**MODEL, 'web_pages_read': 3}


def claim(store, owner, connection, request='query', *, hidden=False):
    payload = {'text': 'synthetic request'}
    if hidden:
        payload['display_v1'] = {'kind': 'hidden'}
    row, inserted = store.admissions.admit(epoch=owner.epoch, principal_id=connection.actor.subject,
                                           session_id='s', request_id=request, payload=payload)
    assert inserted
    claimed = store.admissions.claim(epoch=owner.epoch, session_id='s', head=row.admission_id)
    assert claimed and claimed.admission_id == row.admission_id
    return admission_row(claimed)


def prepared(row, witness, *, forged=None):
    # Text and arbitrary model/tool results are deliberately misleading.
    result = {
        'result': {'final_response': 'Model: other. Read 99 pages.', 'messages': [],
                   'completed': True, 'activity_facts_v1': RESEARCH, WITNESS: RESEARCH, STORED: forged},
        'usage': {'activity_facts_v1': RESEARCH},
        WITNESS: witness, STORED: forged,
    }
    return prepare_result(row, '', 'completed', result)


def settle(store, row, witness, *, forged=None, outcome='completed'):
    _, result = prepared(row, witness, forged=forged)
    store.admissions.settle(epoch=row['owner_epoch'], admission_id=row['admission_id'],
                            generation=row['generation'], outcome=outcome, result=result)


async def read(link, row):
    frame = await _call(link, METHOD, admission_id=row['admission_id'])
    assert set(frame['result']) == {'facts'}
    return frame['result']['facts']


def projection(row, fields):
    return {'ref': asdict(REF), 'admission_id': row['admission_id'], 'sequence': row['seq'],
            'authority_epoch': row['owner_epoch'], 'execution_generation': row['generation'], **fields}


@pytest.mark.asyncio
async def test_scoped_read_reopens_only_published_completed_claim_without_full_result(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    link = _connection(authority)
    with store:
        desc = await link.dispatch({'id': 1, 'method': 'runtime.describe', 'params': {}})
        assert 'admission-activity-facts-v1' in desc['result']['capabilities']
        row = claim(store, authority, link)
        assert await read(link, row) is None
        witness = attest_activity(REF, row, RESEARCH)
        assert witness is not None
        settle(store, row, witness)
        before = store.admissions.list(session_id='s', pending_only=False)

        def never(*args, **kwargs):
            raise AssertionError('A metadata lookup must not load a saved response')
        monkeypatch.setattr(type(store.admissions), 'settled_result', never)
        live = authority.sessions['s']
        with monkeypatch.context() as patch:
            patch.setitem(live.settling, row['admission_id'], row)
            assert await read(link, row) is None
        assert await read(link, row) == projection(row, RESEARCH)
        another = _connection(authority)
        assert await read(another, row) == projection(row, RESEARCH)
        legacy = (await _call(link, 'prompt.receipt', admission_id=row['admission_id'], activity_v2_after=0))['result']
        assert set(legacy) == {'ref', 'admission_id', 'status', 'outcome', 'sequence',
                               'authority_epoch', 'execution_generation', 'activity_v2'}
        assert legacy['status'] == 'terminal'
        health = await _call(link, 'prompt.activity.health', admission_id=row['admission_id'])
        assert health['result'] == {'sample': None}
        assert store.admissions.list(session_id='s', pending_only=False) == before
        assert live.task is None

    with open_persistence(profile_scope(home=tmp_path)) as reopened:
        epoch = reopened.runtime.begin_epoch(instance_id='restarted')
        next_owner = SessionAuthority(authority.runner, profile_id=REF.profile_id, instance_id='restarted',
                                      epoch=epoch, persistence=reopened)
        next_owner.sessions['s'] = LiveSession(live.source, 'route')
        assert epoch > row['owner_epoch']
        assert await read(_connection(next_owner), row) == projection(row, RESEARCH)
        assert next_owner.sessions['s'].task is None


@pytest.mark.asyncio
async def test_forged_json_wrong_claim_and_hidden_or_failed_admissions_never_project(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    link = _connection(authority)
    with store:
        row = claim(store, authority, link)
        valid = attest_activity(REF, row, RESEARCH)
        settle(store, row, asdict(valid), forged={'binding': valid.binding, 'facts': RESEARCH})
        assert await read(link, row) is None
        for key, changed in [('generation', 88), ('owner_epoch', 88), ('seq', 88), ('principal_id', 'other'),
                             ('admission_id', 'different')]:
            row = claim(store, authority, link, request=key)
            witness = attest_activity(REF, {**row, key: changed}, MODEL)
            assert witness is not None
            settle(store, row, witness)
            assert await read(link, row) is None
        wrong_ref = type(REF)('other-profile', REF.session_id)
        row = claim(store, authority, link, request='different-profile')
        settle(store, row, attest_activity(wrong_ref, row, MODEL))
        assert await read(link, row) is None
        for e in ('failed', 'interrupted', 'hidden'):
            row = claim(store, authority, link, request=e, hidden=e == 'hidden')
            settle(store, row, attest_activity(REF, row, MODEL), outcome='completed' if e == 'hidden' else e)
            assert await read(link, row) is None


@pytest.mark.asyncio
async def test_untrusted_fields_and_authority_changes_do_not_grant_access(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    link = _connection(authority)
    with store:
        row = claim(store, authority, link)
        settle(store, row, attest_activity(REF, row, MODEL))
        assert await read(link, row) == projection(row, MODEL)
        for extra in ({'profile': 'elsewhere'}, {'include_result': True}, {'endpoint': 'spark'},
                      {'session_id': ''}, {'admission_id': 1}, {'admission_id': ''}):
            bad = await _call(link, METHOD, **{'admission_id': row['admission_id'], **extra})
            assert bad['error']['data']['reason'] == 'invalid_params'
        foreign = AuthorityConnection(authority, object(), {'user_id': 'other'})
        foreign.subscriptions['s'] = object()
        assert await read(foreign, row) is None
        for peer, expected in (
            (AuthorityConnection(authority, object(), {'user_id': 'human'}), 'not_found'),
            (AuthorityConnection(authority, object(), {'user_id': 'human', 'capabilities': ['session:read']}),
             'permission_denied'),
        ):
            if expected == 'permission_denied':
                peer.subscriptions['s'] = object()
            error = await _call(peer, METHOD, admission_id=row['admission_id'])
            assert error['error']['data']['reason'] == expected
        # The same row without terminal journal evidence belongs to a legacy or inconsistent writer.
        raw_holder(store)._execute_write(lambda conn: conn.execute(
            "DELETE FROM session_admission_activity WHERE kind='terminal' AND admission_id=?", (row['admission_id'],)))
        assert await read(link, row) is None


@pytest.mark.asyncio
async def test_replaced_subscription_during_read_fails_closed(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    link = _connection(authority)
    with store:
        row = claim(store, authority, link)
        settle(store, row, attest_activity(REF, row, RESEARCH))
        kind = type(store.admissions)
        previous = kind.terminal_activity_facts
        started, proceed = Event(), Event()

        def wait(self, **kwargs):
            started.set()
            assert proceed.wait(5)
            return previous(self, **kwargs)

        monkeypatch.setattr(kind, 'terminal_activity_facts', wait)
        pending = asyncio.create_task(_call(link, METHOD, admission_id=row['admission_id']))
        try:
            assert await asyncio.to_thread(started.wait, 3)
            link.subscriptions['s'] = object()
        finally:
            proceed.set()
        assert (await pending)['error']['data']['reason'] == 'not_found'


@pytest.mark.asyncio
async def test_unknown_result_cannot_publish_facts_until_same_epoch_explicit_resolution(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    link = _connection(authority)
    with store:
        row = claim(store, authority, link)
        status, saved = prepared(row, attest_activity(REF, row, MODEL))
        claim_key = dict(epoch=authority.epoch, admission_id=row['admission_id'], generation=row['generation'])
        store.admissions.mark_unknown(**claim_key)
        assert await read(link, row) is None
        store.admissions.resolve_unknown(**claim_key, captured=CapturedResult(status, saved))
        assert await read(link, row) == projection(row, MODEL)


@pytest.mark.parametrize('fields', [
    {'inference_endpoint': 'untrusted'}, {'reported_model': None}, {'reported_model': 'https://example.invalid'},
    {'reported_model': 'host/path'}, {'reported_model': 'host.local'}, {'reported_model': 'sk-fake-fixture'},
    {'reported_model': 'fixture\nhidden'}, {'reported_model': 'a' * 81}, {'reported_model': 'a' * 32},
    {'host': 'fake'}, {'web_pages_read': True}, {'web_pages_read': 0}, {'web_pages_read': 5},
    {'web_pages_read': 1.0}, {'web_pages_read': '1'}, {'web_pages_read': None},
    {'inference_endpoint': 'pi_helper', 'web_pages_read': 1}, {'reported_model': 'tiny-fast', 'web_pages_read': 2},
])
def test_only_bounded_typed_facts_are_eligible(fields):
    row = dict(admission_id='id', principal_id='user', target_session_id='s', seq=1, status='started',
               owner_epoch=1, generation=1, intent='queue')
    assert attest_activity(REF, row, MODEL) is not None
    assert attest_activity(REF, row, {**MODEL, 'inference_endpoint': 'pi_helper'}) is not None
    assert attest_activity(REF, row, {**MODEL, **fields}) is None
    assert attest_activity(REF, {**row, 'target_session_id': 'other'}, MODEL) is None
    assert attest_activity(REF, {**row, 'status': 'queued'}, MODEL) is None
