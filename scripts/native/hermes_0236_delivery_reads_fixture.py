"""Authenticated read receipts over the isolated Hermes private-note candidate."""
import asyncio
import re

import pytest
from gateway.session_controls import AuthorityConnection
from gateway.session_private_notes import admit_private_note
from persistence_assembly import close_stores_under
from tests.gateway.test_scheduled_delivery_identity import _connection, _noted, _page
from tests.gateway.test_session_end_delegations import _local, _record_turns
from tests.gateway.test_session_stored_reads import _call

FLAGS = {'include_delivery_identity': True, 'include_private_notes': True}


def _owner(authority, user='test-owner'):
    return AuthorityConnection(authority, object(), {
        'provider': 'local', 'user_id': user, 'profile_id': authority.profile_id,
        'instance_id': authority.instance_id, 'capabilities': ['session:read', 'session:control', 'session:operator'],
    })


def _mark(authority, session, note):
    return dict(session_id=session, row_id=note['row_id'], delivery_id=note['delivery']['id'],
                instance_id=authority.instance_id, authority_epoch=authority.epoch)


@pytest.mark.asyncio
async def test_exact_mark_reaches_already_caught_up_device_and_survives_reconnect(tmp_path, monkeypatch):
    runner, authority, ref, actor = await _local(tmp_path, monkeypatch)
    turns = _record_turns(runner)
    sender, other = _owner(authority), _connection(authority)
    session = ref.session_id
    try:
        for i in (1, 2):
            await admit_private_note(authority, actor, ref, event_id='message-' + str(i), text='same text')
            await authority._drain(ref)
        initial = await _page(other, session, order='oldest', **FLAGS)
        assert initial['delivery_reads'] == []
        first, second = _noted(initial['rows'])
        params = _mark(authority, session, second)
        assert first['delivery']['id'] != params['delivery_id']
        pair = await asyncio.gather(*(_call(client, 'session.delivery.read', **params)
                                    for client in (sender, sender)))
        for response in pair:
            assert response.get('result') == {**params, 'read': True}, response
        next_page = await _page(other, session, order='oldest', cursor=initial['next_cursor'], **FLAGS)
        assert not next_page['rows'] and next_page['delivery_reads'] == [params['delivery_id']]
        assert next_page['next_cursor'] != initial['next_cursor']
        quiet = await _page(other, session, order='oldest', cursor=next_page['next_cursor'], **FLAGS)
        assert not quiet['rows'] and quiet['delivery_reads'] == []
        assert quiet['next_cursor'] == next_page['next_cursor']
        await other.close()
        other = _connection(authority)
        latest = await _page(other, session, order='latest', **FLAGS)
        assert latest['delivery_reads'] == [params['delivery_id']]
        assert 'delivery_reads' not in await _page(other, session, include_delivery_identity=True)
        assert authority.persistence.sessions.get(session).last_read_at is None
        assert turns == []
    finally:
        await sender.close()
        await other.close()
        close_stores_under(tmp_path)


@pytest.mark.asyncio
async def test_read_rejects_other_owner_profile_forged_delivery_stale_epoch_and_changed_row(tmp_path, monkeypatch):
    _, authority, ref, actor = await _local(tmp_path, monkeypatch)
    owner, foreign, observer = _owner(authority), _owner(authority, 'other'), _connection(authority)
    sid = ref.session_id
    try:
        await admit_private_note(authority, actor, ref, event_id='first', text='fixture')
        await authority._drain(ref)
        note, = _noted((await _page(owner, sid, **FLAGS))['rows'])
        params = _mark(authority, sid, note)
        assert re.fullmatch('[0-9a-f]{64}', params['delivery_id'])
        for connection, changed in (
            (observer, {}), (foreign, {}), (owner, dict(session_id='wrong-session')),
            (owner, dict(delivery_id='d' * 64)), (owner, dict(row_id=params['row_id'] + 1)),
            (owner, dict(row_id=True)), (owner, dict(authority_epoch=authority.epoch + 1)),
            (owner, dict(instance_id='different')), (owner, dict(profile='other')),
            (owner, dict(command='unexpected')),
        ):
            answer = await _call(connection, 'session.delivery.read', **{**params, **changed})
            assert 'error' in answer and 'result' not in answer, answer
        reply = await _call(foreign, 'session.transcript', session_id=sid, **FLAGS)
        assert reply['error']['data']['reason'] == 'permission_denied'
        assert not (await _page(owner, sid, **FLAGS))['delivery_reads']
        for invalid in ('r1.01.x', 'r1.9223372036854775808.x', 'r1.3.@@'):
            answer = await _call(owner, 'session.transcript', session_id=sid, order='oldest', cursor=invalid, **FLAGS)
            assert answer['error']['data']['reason'] == 'invalid_params'
    finally:
        for client in (owner, foreign, observer):
            await client.close()
        close_stores_under(tmp_path)


@pytest.mark.asyncio
async def test_scheduled_read_and_same_conversation_compaction(tmp_path, monkeypatch):
    from cron import scheduler_delivery
    from tests.gateway.test_session_stored_reads import _compact_carrying_tail, _summary
    from tests.gateway.test_unviewed_completion_notes import _target
    runner, authority, ref, actor = await _local(tmp_path, monkeypatch)
    owner, second = _owner(authority), _connection(authority)
    sid = ref.session_id
    job = {'id': 'job-fixture', 'name': 'digest', 'deliver': 'origin',
           'origin': {'platform': 'local', 'chat_id': sid}}
    turns = _record_turns(runner)
    try:
        error = await asyncio.to_thread(scheduler_delivery._deliver_result, job, 'fixture digest',
                                        adapters=runner.adapters, loop=asyncio.get_running_loop())
        assert error is None
        await authority._drain(ref)
        await admit_private_note(authority, actor, ref, event_id='other', text='separate note')
        await authority._drain(ref)
        first, private = _noted((await _page(owner, sid, **FLAGS))['rows'])
        assert first['delivery']['kind'] == 'scheduled'
        params = _mark(authority, sid, first)
        assert (await _call(owner, 'session.delivery.read', **params))['result'] == {**params, 'read': True}
        _compact_carrying_tail(authority.persistence, _target(runner, authority, ref), _summary('fixture', 2), tail_rows=2)
        page = await _page(second, sid, order='latest', **FLAGS)
        assert page['delivery_reads'] == [params['delivery_id']]
        assert {row['delivery']['id'] for row in _noted(page['rows'])} == {
            params['delivery_id'], private['delivery']['id']}
        assert turns == []
    finally:
        await owner.close()
        await second.close()
        close_stores_under(tmp_path)
