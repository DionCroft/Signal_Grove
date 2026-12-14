"""Run with the isolated private-note candidate and Hermes 0.23.6's synthetic local fixture."""
import asyncio
from dataclasses import replace
import json
import re

import pytest

from gateway.session_private_notes import admit_private_note, projected_delivery
from persistence.core.errors import AuthorityRefusal
from persistence_assembly import close_stores_under
from tests.gateway.test_scheduled_delivery_identity import _connection, _noted, _page
from tests.gateway.test_session_end_delegations import _local, _record_turns
from tests.gateway.test_session_stored_reads import _call

FLAGS = {'include_delivery_identity': True, 'include_private_notes': True}


def _admissions(authority, ref, body):
    rows = authority.persistence.admissions.list(session_id=ref.session_id, pending_only=False)
    return [row for row in rows if row.payload.get('text') == body]


@pytest.mark.asyncio
async def test_private_message_reconnect_and_duplicate_race(tmp_path, monkeypatch):
    runner, authority, ref, actor = await _local(tmp_path, monkeypatch)
    owner = _connection(authority)
    turns = _record_turns(runner)
    body = "Fixture ready\nhttps://example.invalid/result"
    session = ref.session_id
    async def queue(event='source-event-1', text=body, existing=False):
        return await admit_private_note(authority, actor, ref, event_id=event, text=text, existing_only=existing)
    try:
        assert 'session-private-notes-v1' in (await _call(owner, 'runtime.describe'))['result']['capabilities']
        with pytest.raises(AuthorityRefusal):
            await queue(existing=True)
        assert not _admissions(authority, ref, body)
        assert sorted(await asyncio.gather(queue(), queue())) == ['existing', 'queued']
        assert _noted((await _page(owner, session, **FLAGS))['rows']) == []
        await authority._drain(ref)
        assert await queue(existing=True) == 'existing'
        with pytest.raises(AuthorityRefusal):
            await queue(text='changed content')
        assert len(_admissions(authority, ref, body)) == 1
        assert not _noted((await _page(owner, session, include_delivery_identity=True))['rows'])
        page = await _page(owner, session, order='oldest', **FLAGS)
        note, = _noted(page['rows'])
        assert note['text'] == body
        assert note['delivery']['kind'] == 'private'
        assert re.fullmatch('[0-9a-f]{64}', note['delivery']['id'])
        assert 'source-event' not in json.dumps(note)
        assert 'completion_note' not in json.dumps(note)
        assert 'completion_admission' not in json.dumps(note)
        await owner.close()
        owner = _connection(authority)
        assert not (await _page(owner, session, order='oldest', cursor=page['next_cursor'], **FLAGS))['rows']
        assert _noted((await _page(owner, session, order='latest', **FLAGS))['rows']) == [note]
        assert await queue(event='source-event-2') == 'queued'
        await authority._drain(ref)
        later = await _page(owner, session, order='oldest', cursor=page['next_cursor'], **FLAGS)
        second, = _noted(later['rows'])
        assert second['text'] == body and second['delivery'] != note['delivery']
        assert len(_admissions(authority, ref, body)) == 2
        assert turns == []
    finally:
        await owner.close()
        close_stores_under(tmp_path)


@pytest.mark.asyncio
async def test_private_message_refuses_foreign_target_and_unverified_input(tmp_path, monkeypatch):
    runner, authority, ref, actor = await _local(tmp_path, monkeypatch)
    owner = _connection(authority)
    turns = _record_turns(runner)
    try:
        for sender, target in (
            (replace(actor, subject='foreign', capabilities=actor.capabilities | {'session:operator'}), ref),
            (replace(actor, profile_id='foreign'), ref),
            (replace(actor, capabilities=frozenset({'session:read'})), ref),
            (actor, replace(ref, session_id='absent')),
            (actor, replace(ref, profile_id='foreign')),
        ):
            with pytest.raises(AuthorityRefusal):
                await admit_private_note(authority, sender, target, event_id='fixture', text='fixture')
        for event, text in (('', 'fixture'), ('bad/id', 'fixture'), ('event', ''), ('event', '\x1b'),
                            ('event', 'a' * 8193), ('event', '\u202eunsafe'), (7, None)):
            with pytest.raises(AuthorityRefusal):
                await admit_private_note(authority, actor, ref, event_id=event, text=text)
        for params in ({'include_private_notes': True}, {**FLAGS, 'include_private_notes': 'true'},
                       {**FLAGS, 'subagent_id': 'child'}):
            answer = await _call(owner, 'session.transcript', session_id=ref.session_id, **params)
            assert answer['error']['data']['reason'] == 'invalid_params'
        assert not _admissions(authority, ref, 'fixture')
        assert not turns
    finally:
        await owner.close()
        close_stores_under(tmp_path)


def test_private_projection_rejects_malformed_provenance_and_changes_scope():
    row = {'role': 'user', 'display_kind': 'internal_notification', 'row_kind': 'message', 'row_id': 9}
    identity = json.dumps(['private-note-v1', 'local-chat', 'd' * 64])
    scope = ('profile', 'chat')
    admission = 'a' * 32
    first = projected_delivery(row, scope, admission, [identity])
    assert first and first != projected_delivery(row, ('profile', 'second'), admission, [identity])
    for invalid in ([], [identity, identity], ['not-json'], [json.dumps(['cron', 'local-chat', 'd' * 64])],
                    [json.dumps(['private-note-v1', 'local-chat', 'short'])]):
        assert projected_delivery(row, scope, admission, invalid) is None
    assert projected_delivery(dict(row, role='assistant'), scope, admission, [identity]) is None
    assert projected_delivery(row, scope, 'bad', [identity]) is None
