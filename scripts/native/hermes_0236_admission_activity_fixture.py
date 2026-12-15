from __future__ import annotations

import asyncio

import pytest

from gateway import session_finite
from gateway.session_authority import LiveSession, SessionAuthority, admission_row
from gateway.session_contract import Submission
from gateway.session_controls import AuthorityConnection
from persistence.sqlite.authority import _admission_activity, _admission_store
from persistence_assembly import open_persistence, profile_scope
from tests.fixtures.storage_seed import seed_session
from tests.gateway.test_prompt_queued_controls import _call, _connection
from tests.gateway.test_session_authority_cancel_settlement import REF, _authority


async def activity(connection, **params):
    response = await _call(connection, 'prompt.receipt', **params)
    assert 'error' not in response, response
    return response['result']


def kinds(receipt):
    return [event['kind'] for event in receipt['activity']]


@pytest.mark.asyncio
async def test_canonical_activity_order_reopen_cursors_and_isolation(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    primary = _connection(authority)
    reader = AuthorityConnection(authority, object(), {'user_id': 'human'})
    stranger = AuthorityConnection(authority, object(), {'user_id': 'another-principal'})
    other_profile = AuthorityConnection(authority, object(), {'user_id': 'human', 'profile_id': 'other'})
    claimed, release = asyncio.Event(), asyncio.Event()
    received = iter((1797145601000, 1797145600000, 1797145602000))
    monkeypatch.setattr(_admission_activity, 'time_ns', lambda: next(received) * 1_000_000)
    calls = []
    source = authority.sessions['s'].source

    async def execute(_authority, _ref, row):
        calls.append(row['admission_id'])
        claimed.set()
        await asyncio.wait_for(release.wait(), 10)
        return 'fixture result'

    monkeypatch.setattr(session_finite, 'execute_finite_admission', execute)
    with store:
        described = await primary.dispatch({'id': 1, 'method': 'runtime.describe', 'params': {}})
        assert 'admission-activity-v1' in described['result']['capabilities']
        with monkeypatch.context() as patch:
            patch.setattr(authority, '_schedule', lambda ref: None)
            submitted = await _call(primary, 'prompt.submit', input_id='fixture-input', text='fixture prompt')
            assert submitted['result']['status'] == 'queued'
            await _call(primary, 'prompt.submit', input_id='fixture-input', text='fixture prompt')
        first = await activity(primary, input_id='fixture-input', activity_after=0)
        assert kinds(first) == ['admitted']
        admission_id = first['admission_id']
        assert 'activity' not in await activity(primary, admission_id=admission_id)
        reader_pre = await activity(reader, admission_id=admission_id, activity_after=0)
        assert reader_pre == first
        assert not reader.subscriptions

        authority._schedule(REF)
        await asyncio.wait_for(claimed.wait(), 10)
        started = await activity(primary, input_id='fixture-input', activity_after=0)
        assert started['status'] == 'started'
        assert kinds(started) == ['admitted', 'claimed']
        assert 's' not in authority.adopted
        generation = started['execution_generation']
        claim_row = admission_row(store.admissions.get(admission_id=admission_id))
        one, two = await asyncio.gather(activity(primary, input_id='fixture-input', activity_after=1),
                                        activity(reader, admission_id=admission_id, activity_after=0))
        assert kinds(one) == ['claimed']
        assert one['activity'] == two['activity'][1:]
        release.set()
        task = authority.sessions['s'].task
        if task is not None:
            await asyncio.wait_for(task, 10)
        completed = await activity(primary, input_id='fixture-input', activity_after=0)
        assert completed['status'] == 'terminal'
        assert kinds(completed) == ['admitted', 'claimed', 'terminal']
        assert [entry['event_id'] for entry in completed['activity']] == [
            f'{admission_id}:{sequence}' for sequence in range(1, 4)]
        assert [entry['sequence'] for entry in completed['activity']] == [1, 2, 3]
        assert [entry['recorded_at_ms'] for entry in completed['activity']] == [
            1797145601000, 1797145600000, 1797145602000]
        assert completed['activity'][1]['execution_generation'] == generation
        assert completed['activity'][2]['execution_generation'] == generation
        assert set(completed['activity'][0]) == {
            'kind', 'event_id', 'sequence', 'authority_epoch', 'execution_generation', 'recorded_at_ms'}
        assert (await activity(reader, admission_id=admission_id, activity_after=3))['activity'] == []

        # The control grant can read the legacy receipt. Its history still requires exact ownership.
        assert (await activity(stranger, admission_id=admission_id, activity_after=0))['activity'] == []
        for peer, fields, expected in (
            (stranger, {'input_id': 'fixture-input'}, 'not_found'),
            (other_profile, {'admission_id': admission_id}, 'profile_mismatch'),
            (reader, {'admission_id': admission_id, 'session_id': 'other-chat'}, 'not_found'),
            (reader, {'admission_id': admission_id, 'activity_after': -1}, 'invalid_params'),
            (reader, {'admission_id': admission_id, 'activity_after': True}, 'invalid_params'),
            (reader, {'admission_id': admission_id, 'activity_after': 1 << 63}, 'invalid_params'),
        ):
            result = await _call(peer, 'prompt.receipt', **({'activity_after': 0} | fields))
            assert result['error']['data']['reason'] == expected, result
        live = authority.sessions['s']
        with monkeypatch.context() as patch:
            patch.setitem(live.settling, admission_id, claim_row)
            held = await activity(reader, input_id='fixture-input', activity_after=2)
            assert held['status'] == 'started'
            assert not held['activity']
        assert kinds(await activity(reader, input_id='fixture-input', activity_after=2)) == ['terminal']

    with open_persistence(profile_scope(home=tmp_path)) as reopened:
        next_epoch = reopened.runtime.begin_epoch(instance_id='new-gateway')
        restarted = SessionAuthority(authority.runner, profile_id=REF.profile_id, instance_id='new-gateway',
                                     epoch=next_epoch, persistence=reopened)
        restarted.sessions['s'] = LiveSession(source, 'route')
        after = AuthorityConnection(restarted, object(), {'user_id': 'human'})
        replay = await activity(after, input_id='fixture-input', activity_after=0)
        assert replay == completed
        assert calls == [admission_id]
        assert restarted.sessions['s'].task is None


@pytest.mark.asyncio
async def test_atomic_admission_and_settlement_rollback_and_no_duplicate_ids(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    peer = _connection(authority)
    monkeypatch.setattr(authority, '_schedule', lambda ref: None)
    original = _admission_store.append_activity

    def fail_after_write(conn, admission_id, kind):
        row = conn.execute('SELECT status FROM session_admissions WHERE admission_id=?', (admission_id,)).fetchone()
        assert row[0] == ('queued' if kind == 'admitted' else 'terminal')
        original(conn, admission_id, kind)
        raise RuntimeError('fixture interrupted writer after journal append')

    with store:
        request = Submission('rollback-input', REF, {'text': 'fixture text'}, 'queue')
        with monkeypatch.context() as patch:
            patch.setattr(_admission_store, 'append_activity', fail_after_write)
            with pytest.raises(RuntimeError, match='fixture interrupted'):
                await authority.submit(peer.actor, request)
        assert not store.admissions.find(principal_id=peer.actor.subject, session_id='s', request_id='rollback-input')
        admitted = await authority.submit(peer.actor, request)
        claim = store.admissions.claim(epoch=authority.epoch, session_id='s')
        assert claim.admission_id == admitted.admission_id
        settle = {'epoch': authority.epoch, 'admission_id': claim.admission_id,
                  'generation': claim.generation, 'outcome': 'completed'}
        with monkeypatch.context() as patch:
            patch.setattr(_admission_store, 'append_activity', fail_after_write)
            with pytest.raises(RuntimeError, match='fixture interrupted'):
                store.admissions.settle(**settle)
        currently = await activity(peer, input_id='rollback-input', activity_after=0)
        assert currently['status'] == 'started'
        assert kinds(currently) == ['admitted', 'claimed']
        store.admissions.settle(**settle)
        settled = await activity(peer, input_id='rollback-input', activity_after=0)
        assert kinds(settled) == ['admitted', 'claimed', 'terminal']
        assert [entry['sequence'] for entry in settled['activity']] == [1, 2, 3]


@pytest.mark.asyncio
async def test_unknown_durable_recovery_and_resolution_not_replayed(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    peer = _connection(authority)
    monkeypatch.setattr(authority, '_schedule', lambda ref: None)
    with store:
        admitted = await authority.submit(peer.actor, Submission('lost-owner', REF, {'text': 'fixture'}, 'queue'))
        claim = store.admissions.claim(epoch=authority.epoch, session_id='s')
        epoch = store.runtime.begin_epoch(instance_id='recovery-gateway')
        assert store.admissions.recover(epoch=epoch) == 1
        assert store.admissions.recover(epoch=epoch) == 0
        recovered = SessionAuthority(authority.runner, profile_id=REF.profile_id, instance_id='recovery-gateway',
                                     epoch=epoch, persistence=store)
        recovered.sessions['s'] = LiveSession(authority.sessions['s'].source, 'route')
        reader = AuthorityConnection(recovered, object(), {'user_id': 'human'})
        unknown = await activity(reader, input_id='lost-owner', activity_after=0)
        assert kinds(unknown) == ['admitted', 'claimed', 'unknown']
        assert unknown['status'] == 'unknown'
        assert unknown['admission_id'] == admitted.admission_id
        assert unknown['activity'][-1]['execution_generation'] == claim.generation
        assert recovered.sessions['s'].task is None
        resolved = await _call(reader, 'prompt.resolve_unknown', admission_id=claim.admission_id,
                               execution_generation=claim.generation)
        assert resolved['result']['status'] == 'terminal'
        after = await activity(reader, input_id='lost-owner', activity_after=0)
        assert kinds(after) == ['admitted', 'claimed', 'unknown', 'terminal']
        assert [entry['sequence'] for entry in after['activity']] == [1, 2, 3, 4]
        from gateway.session_runtime_workers import join_authority_work
        await asyncio.wait_for(join_authority_work(recovered, timeout=5), 10)



@pytest.mark.asyncio
async def test_activity_and_receipt_stay_in_one_snapshot_when_real_claim_commits_before_return(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    peer = _connection(authority)
    monkeypatch.setattr(authority, '_schedule', lambda ref: None)
    repository_type = type(store.admissions)
    original_snapshot = repository_type.activity_snapshot
    observed_claims = []

    def claim_after_sql_snapshot(repository, **params):
        snapshot = original_snapshot(repository, **params)
        if not observed_claims:
            assert snapshot[0].status == 'queued'
            assert [entry.kind for entry in snapshot[1]] == ['admitted']
            # Commit a real FIFO claim after SQLite returns the snapshot but before the
            # canonical handler can serialize it. There is no second receipt/event read.
            claim = store.admissions.claim(epoch=authority.epoch, session_id='s')
            observed_claims.append(claim)
        return snapshot

    monkeypatch.setattr(repository_type, 'activity_snapshot', claim_after_sql_snapshot)
    with store:
        initial = await _call(peer, 'prompt.submit', input_id='snapshot-race', text='fixture')
        admission_id = initial['result']['admission_id']
        before = await activity(peer, input_id='snapshot-race', activity_after=0)
        assert before['status'] == 'queued' and kinds(before) == ['admitted']
        assert len(observed_claims) == 1 and observed_claims[0].admission_id == admission_id
        assert store.admissions.get(admission_id=admission_id).status == 'started'
        after = await activity(peer, input_id='snapshot-race', activity_after=1)
        assert after['status'] == 'started' and kinds(after) == ['claimed']
        assert before['admission_id'] == after['admission_id'] == admission_id
