"""Exercise current durable admission receipts through the canonical dispatcher."""
from __future__ import annotations

import asyncio
from dataclasses import replace

import pytest

from gateway import session_finite
from gateway.session_authority import LiveSession, SessionAuthority
from gateway.session_contract import Submission
from gateway.session_controls import AuthorityConnection
from tests.fixtures.storage_seed import seed_session
from tests.gateway.test_prompt_queued_controls import _call, _connection
from tests.gateway.test_session_authority_cancel_settlement import REF, _authority
from tui_gateway.contracts.registry import CANONICAL_METHODS


async def receipt(connection, **selectors):
    response = await _call(connection, 'prompt.receipt', **selectors)
    assert 'error' not in response, response
    return response['result']


@pytest.mark.asyncio
async def test_lost_ack_current_receipt_survives_claim_and_owner_restart(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    connection = _connection(authority)
    frames = []
    authority.sessions['s'].event_stream.observers.add(frames.append)
    claimed, release = asyncio.Event(), asyncio.Event()
    executed = []

    async def execute(_authority, _ref, row):
        executed.append(row['admission_id'])
        claimed.set()
        await asyncio.wait_for(release.wait(), 10)
        return 'done'

    monkeypatch.setattr(session_finite, 'execute_finite_admission', execute)
    with store:
        initial_replay = authority.sessions['s'].event_stream.watermark()[0]
        with monkeypatch.context() as patch:
            patch.setattr(authority, '_schedule', lambda ref: None)
            # Only the client input ID remains after the submit acknowledgment is lost.
            await _call(connection, 'prompt.submit', input_id='client-id', text='fixture text')
        queued = await receipt(connection, input_id='client-id')
        assert queued['status'] == 'queued'
        assert queued['execution_generation'] is None
        assert set(queued) == {'admission_id', 'authority_epoch', 'ref', 'sequence', 'status', 'outcome',
                               'execution_generation'}
        assert queued == await receipt(connection, admission_id=queued['admission_id'])
        authority._schedule(REF)
        await asyncio.wait_for(claimed.wait(), 10)
        assert len(executed) == 1
        assert 's' not in authority.adopted  # a durable claim can precede agent adoption
        started = await receipt(connection, input_id='client-id')
        assert started['status'] == 'started'
        assert started['execution_generation'] is not None
        assert started['admission_id'] == queued['admission_id']
        message_start, = [frame['params'] for frame in frames if frame['params']['type'] == 'message.start']
        assert message_start['admission_id'] == queued['admission_id']
        assert message_start['execution_generation'] == started['execution_generation']
        release.set()
        task = authority.sessions['s'].task
        if task is not None:
            await asyncio.wait_for(task, 10)
        terminal = await receipt(connection, input_id='client-id')
        assert (terminal['status'], terminal['outcome']) == ('terminal', 'completed')
        terminal_snapshot = store.admissions.list(session_id='s', pending_only=False)

        epoch = store.runtime.begin_epoch(instance_id='next-gateway')
        recovered = SessionAuthority(authority.runner, profile_id=REF.profile_id, instance_id='next-gateway',
                                     epoch=epoch, persistence=store)
        recovered.sessions['s'] = LiveSession(authority.sessions['s'].source, 'route')
        assert recovered.sessions['s'].event_stream.watermark()[0] != initial_replay
        new_connection = AuthorityConnection(recovered, object(), {'user_id': 'human'})
        assert not new_connection.subscriptions
        assert await receipt(new_connection, input_id='client-id') == terminal
        assert await receipt(new_connection, admission_id=terminal['admission_id']) == terminal
        assert not new_connection.subscriptions
        assert store.admissions.list(session_id='s', pending_only=False) == terminal_snapshot
        assert executed == [terminal['admission_id']]


@pytest.mark.asyncio
async def test_receipt_lookup_scopes_exact_key_and_keeps_legacy_control(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    monkeypatch.setattr(authority, '_schedule', lambda ref: None)
    primary = _connection(authority)
    stranger = AuthorityConnection(authority, object(), {'user_id': 'other'})
    refused = AuthorityConnection(authority, object(), {'user_id': 'human', 'capabilities': ['session:read']})
    other_profile = AuthorityConnection(authority, object(), {'user_id': 'human', 'profile_id': 'another'})
    with store:
        seed_session(store, 'other-chat', 'test')
        authority.sessions['other-chat'] = LiveSession(authority.sessions['s'].source, 'other-route')
        original = await authority.submit(primary.actor, Submission('same-id', REF, {'text': 'first'}, 'queue'))
        second = await authority.submit(primary.actor, Submission(
            'same-id', replace(REF, session_id='other-chat'), {'text': 'second'}, 'queue'))
        exact = await receipt(primary, input_id='same-id')
        assert exact['admission_id'] == original.admission_id
        other = await receipt(primary, input_id='same-id', session_id='other-chat')
        assert other['admission_id'] == second.admission_id
        assert (await receipt(stranger, admission_id=original.admission_id)) == exact

        for peer, reason, selectors in (
            (stranger, 'not_found', {'input_id': 'same-id'}),
            (primary, 'not_found', {'input_id': 'unseen-id'}),
            (refused, 'permission_denied', {'input_id': 'same-id'}),
            (other_profile, 'profile_mismatch', {'input_id': 'same-id'}),
            (primary, 'invalid_params', {'input_id': 'same-id', 'admission_id': original.admission_id}),
            (primary, 'invalid_params', {'input_id': ''}),
            (primary, 'invalid_params', {'input_id': None}),
            (primary, 'invalid_params', {'input_id': True}),
            (primary, 'invalid_params', {'input_id': 'x' * 1025}),
            (primary, 'invalid_params', {'input_id': chr(0xd800)}),
            (primary, 'invalid_params', {}),
            (primary, 'invalid_params', {'input_id': 'same-id', 'principal_id': 'other'}),
        ):
            response = await _call(peer, 'prompt.receipt', **selectors)
            assert response['error']['data']['reason'] == reason, response
        assert len(store.admissions.list(session_id='s', pending_only=False)) == 1
        assert len(store.admissions.list(session_id='other-chat', pending_only=False)) == 1
        CANONICAL_METHODS['prompt.receipt'].result.model_validate(exact)



@pytest.mark.asyncio
async def test_owner_recovery_leaves_interrupted_claim_unknown(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    monkeypatch.setattr(authority, '_schedule', lambda ref: None)
    phone_identity = {'provider': 'self-hosted', 'user_id': 'fixture-login-before'}
    phone = AuthorityConnection(authority, object(), phone_identity)
    source = authority.sessions['s'].source
    with store:
        pending = await authority.submit(phone.actor, Submission('lost-claim', REF, {'text': 'fixture'}, 'queue'))
        claim = store.admissions.claim(epoch=authority.epoch, session_id=REF.session_id)
        assert claim.admission_id == pending.admission_id
        epoch = store.runtime.begin_epoch(instance_id='restarted')
        assert store.admissions.recover(epoch=epoch) == 1
        recovered = SessionAuthority(authority.runner, profile_id=REF.profile_id, instance_id='restarted',
                                     epoch=epoch, persistence=store)
        recovered.sessions['s'] = LiveSession(source, 'route')
        renewed = AuthorityConnection(recovered, object(), {**phone_identity, 'user_id': 'fixture-renewed'})
        assert renewed.actor.subject == phone.actor.subject
        snapshot = store.admissions.list(session_id='s', pending_only=False)
        unknown = await receipt(renewed, input_id='lost-claim')
        assert unknown['status'] == 'unknown'
        assert unknown['admission_id'] == pending.admission_id
        assert unknown['execution_generation'] == claim.generation
        assert unknown == await receipt(renewed, input_id='lost-claim')
        assert store.admissions.list(session_id='s', pending_only=False) == snapshot
        assert renewed.authority.sessions['s'].task is None
