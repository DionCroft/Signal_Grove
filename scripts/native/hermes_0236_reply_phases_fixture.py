"""Synthetic callbacks on an isolated Hermes 0.23.6 activity-v2 profile."""
import asyncio
from dataclasses import replace
import json
from threading import Event

import pytest

import admission_reply_phases as phases
from gateway.session_authority import LiveSession, SessionAuthority, admission_row
from gateway.session_controls import AuthorityConnection
from persistence.core.errors import AuthorityRefusal
from persistence_assembly import open_persistence, profile_scope
from tests.gateway.test_prompt_queued_controls import _call, _connection
from tests.gateway.test_session_authority_cancel_settlement import REF, _authority


def claim(store, owner, link, hidden=False):
    payload = {'text': 'private prompt'}
    if hidden:
        payload['display_v1'] = {'kind': 'hidden'}
    admission, inserted = store.admissions.admit(
        epoch=owner.epoch, principal_id=link.actor.subject, session_id='s', request_id='fixture', payload=payload)
    assert inserted
    row = admission_row(store.admissions.claim(epoch=owner.epoch, session_id='s', head=admission.admission_id))
    owner._stamp_claim(REF, owner.sessions['s'], row)
    return row


def tool(store, row, kind):
    store.admissions.record_tool_activity(session_id='s', admission_id=row['admission_id'],
                                          epoch=row['owner_epoch'], generation=row['generation'],
                                          step_id='f' * 32, kind=kind, tool='read_file')


def payload(row):
    return dict(session_id='s', admission_id=row['admission_id'])


async def read(proof, link, row):
    response = await proof.read(link, REF, payload(row))
    assert set(response) == {'phases'}
    return response['phases']


async def v2(link, row, cursor=0):
    result = await _call(link, 'prompt.receipt', admission_id=row['admission_id'], activity_v2_after=cursor)
    return result['result']['activity_v2']


def delta(owner, row, text='private reply'):
    return owner.publish_execution('s', row['generation'], 'message.delta', {'text': text})


async def save(turn):
    return await turn.before_ordinary_save('private reply', failed=False, interrupted=False, internal=False)


@pytest.mark.asyncio
async def test_mid_read_handoff_duplicate_callbacks_rollback_and_reopen(tmp_path, monkeypatch):
    store, owner = _authority(tmp_path, monkeypatch)
    first, second = _connection(owner), _connection(owner)
    with store:
        proof = phases.IsolatedReplyPhases(owner)
        row = claim(store, owner, first)
        admission = row['admission_id']
        turn = phases.ReplyPhaseTurn(proof, REF, row)
        desc = await first.dispatch({'id': 1, 'method': 'runtime.describe', 'params': {}})
        assert phases.CAPABILITY not in desc['result']['capabilities']
        assert 'error' in await _call(first, phases.METHOD, admission_id=admission)
        assert await read(proof, first, row) is None
        tool(store, row, 'tool_started')
        before = await v2(first, row)
        assert [e['sequence'] for e in before] == [128, 256, 257]
        first.subscriptions.clear()
        tool(store, row, 'tool_completed')
        assert [e['sequence'] for e in await v2(second, row, 257)] == [258]
        assert not await turn.published_delta()
        # The real native publisher still reports no live delivery. The proof never joins its fanout.
        assert not delta(owner, row)
        monkeypatch.setattr(phases, 'time_ns', lambda: 500_000_000)
        assert await turn.published_delta()
        assert not await turn.published_delta()
        assert not await phases.ReplyPhaseTurn(proof, REF, row).published_delta()
        recorded = await read(proof, second, row)
        expected = dict(ref=dict(profile_id='owned', session_id='s'), admission_id=admission,
                        sequence=row['seq'], authority_epoch=owner.epoch, execution_generation=row['generation'],
                        events=[dict(event_id=f'{admission}:2:text_started', kind='text_started',
                                     after_sequence=258, recorded_at_ms=500)])
        assert recorded == expected
        monkeypatch.setattr(phases, 'time_ns', lambda: 400_000_000)
        assert await save(turn)
        assert not await save(phases.ReplyPhaseTurn(proof, REF, row))
        expected['events'].append(dict(event_id=f'{admission}:2:saving_reply', kind='saving_reply',
                                       after_sequence=258, recorded_at_ms=400))
        assert await read(proof, second, row) == expected
        assert await v2(second, row, 258) == []
        store.admissions.settle(epoch=owner.epoch, admission_id=admission, generation=row['generation'],
                                outcome='completed', result={'final_response': 'private reply'})
        assert [e['sequence'] for e in await v2(second, row, 258)] == [384]
        assert await read(proof, second, row) == expected
        live = owner.sessions['s']
        with monkeypatch.context() as patch:
            patch.setitem(live.settling, admission, row)
            assert await read(proof, second, row) is None
        assert len(store.admissions.list(session_id='s', pending_only=False)) == 1
        with proof.holder._read_ctx() as conn:
            rows = conn.execute('SELECT * FROM session_admission_reply_phases').fetchall()
            assert len(rows) == 2 and 'private' not in json.dumps([dict(r) for r in rows])
    with open_persistence(profile_scope(home=tmp_path)) as reopened:
        epoch = reopened.runtime.begin_epoch(instance_id='later')
        later = SessionAuthority(owner.runner, profile_id=REF.profile_id, instance_id='later',
                                 epoch=epoch, persistence=reopened)
        later.sessions['s'] = LiveSession(live.source, 'route')
        assert epoch > row['owner_epoch']
        reader = _connection(later)
        assert await read(phases.IsolatedReplyPhases(later), reader, row) == expected
        assert [e['sequence'] for e in await v2(reader, row, 257)] == [258, 384]
        assert later.sessions['s'].task is None


@pytest.mark.asyncio
@pytest.mark.parametrize('event,data', [
    ('message.start', {'text': 'started'}), ('status.update', {'text': 'writing'}),
    ('reasoning.delta', {'text': 'private'}), ('message.interim', {'text': 'interim'}),
    ('tool.complete', {'text': 'tool'}), ('message.complete', {'text': 'complete'}),
    ('message.delta', {'text': None}), ('message.delta', {'text': '  '}),
    ('message.delta', {'text': 'private', 'extra': True}), ('message.delta', {'text': 42}),
])
async def test_only_nonblank_managed_text_can_start_the_phase(tmp_path, monkeypatch, event, data):
    store, owner = _authority(tmp_path, monkeypatch)
    with store:
        proof = phases.IsolatedReplyPhases(owner)
        link = _connection(owner)
        row = claim(store, owner, link)
        turn = phases.ReplyPhaseTurn(proof, REF, row)
        owner.publish_execution('s', row['generation'], event, data)
        assert not await turn.published_delta()
        assert await read(proof, link, row) is None
        delta(owner, row)
        assert await turn.published_delta()


@pytest.mark.asyncio
async def test_nonstreaming_consumer_cannot_invent_a_delta_or_a_success(tmp_path, monkeypatch):
    store, owner = _authority(tmp_path, monkeypatch)
    with store:
        proof = phases.IsolatedReplyPhases(owner)
        link = _connection(owner)
        row = claim(store, owner, link)
        turn = phases.ReplyPhaseTurn(proof, REF, row)
        for bad in ({'failed': True}, {'internal': True}, {'interrupted': True}, {'failed': 0},
                    {'reply': None}, {'reply': '   '}):
            values = dict(reply='private', failed=False, internal=False, interrupted=False)
            assert not await turn.before_ordinary_save(**{**values, **bad})
        assert await read(proof, link, row) is None
        assert await save(turn)
        delta(owner, row)
        assert not await phases.ReplyPhaseTurn(proof, REF, row).published_delta()
        events = (await read(proof, link, row))['events']
        assert [e['kind'] for e in events] == ['saving_reply']
        assert events[0]['after_sequence'] == 256
        assert (await _call(link, 'prompt.receipt', admission_id=row['admission_id']))['result']['status'] == 'started'


@pytest.mark.asyncio
async def test_read_is_bound_to_an_exact_attached_visible_owner(tmp_path, monkeypatch):
    store, owner = _authority(tmp_path, monkeypatch)
    with store:
        proof = phases.IsolatedReplyPhases(owner)
        link = _connection(owner)
        row = claim(store, owner, link)
        assert await save(phases.ReplyPhaseTurn(proof, REF, row))
        for bad in ({'session_id': 'elsewhere'}, {'admission_id': 'A' * 32}, {'admission_id': 123},
                    {'after': 0}, {'profile': 'extra'}, {'include_result': True}, {'kind': 'saving_reply'}):
            with pytest.raises(AuthorityRefusal):
                await proof.read(link, REF, {**payload(row), **bad})
        with pytest.raises(AuthorityRefusal):
            await proof.read(link, replace(REF, profile_id='other'), payload(row))
        foreign = AuthorityConnection(owner, object(), {'user_id': 'another'})
        foreign.subscriptions['s'] = object()
        assert await read(proof, foreign, row) is None
        assert await read(proof, link, {**row, 'admission_id': '0' * 32}) is None
        detached = AuthorityConnection(owner, object(), {'user_id': 'human'})
        with pytest.raises(AuthorityRefusal):
            await read(proof, detached, row)
        denied = AuthorityConnection(owner, object(), {'user_id': 'human', 'capabilities': ['session:read']})
        denied.subscriptions['s'] = object()
        with pytest.raises(AuthorityRefusal):
            await read(proof, denied, row)


@pytest.mark.asyncio
@pytest.mark.parametrize('change', ['subscription', 'transport', 'actor', 'session', 'retire'])
async def test_changes_while_reading_withhold_the_snapshot(tmp_path, monkeypatch, change):
    store, owner = _authority(tmp_path, monkeypatch)
    with store:
        proof = phases.IsolatedReplyPhases(owner)
        link = _connection(owner)
        row = claim(store, owner, link)
        assert await save(phases.ReplyPhaseTurn(proof, REF, row))
        original = proof._snapshot
        started, proceed = Event(), Event()

        def wait(*args):
            snapshot = original(*args)
            assert snapshot is not None
            started.set()
            assert proceed.wait(5)
            return snapshot

        monkeypatch.setattr(proof, '_snapshot', wait)
        pending = asyncio.create_task(read(proof, link, row))
        try:
            assert await asyncio.to_thread(started.wait, 3)
            if change == 'subscription':
                link.subscriptions['s'] = object()
            elif change == 'transport':
                del owner.events[link.actor.transport_id]
            elif change == 'actor':
                link.actor = replace(link.actor, capabilities=frozenset())
            elif change == 'session':
                owner.sessions['s'] = LiveSession(owner.sessions['s'].source, 'alternate')
            else:
                owner.retiring = True
        finally:
            proceed.set()
        with pytest.raises(AuthorityRefusal):
            await pending


@pytest.mark.asyncio
@pytest.mark.parametrize('change', ['hidden', 'principal', 'epoch', 'generation', 'sequence', 'retired',
                                    'unrelated-frame', 'stale-writer', 'settled', 'replaced'])
async def test_absent_or_stale_evidence_cannot_be_published(tmp_path, monkeypatch, change):
    store, owner = _authority(tmp_path, monkeypatch)
    with store:
        proof = phases.IsolatedReplyPhases(owner)
        link = _connection(owner)
        row = claim(store, owner, link, hidden=change == 'hidden')
        patched = {'principal': {'principal_id': 'another'}, 'epoch': {'owner_epoch': owner.epoch + 1},
                   'generation': {'generation': row['generation'] + 1}, 'sequence': {'seq': row['seq'] + 1}}
        turn = phases.ReplyPhaseTurn(proof, REF, {**row, **patched.get(change, {})})
        delta(owner, row)
        if change == 'unrelated-frame':
            owner.sessions['s'].event_stream.publish('s', {'text': 'private'}, event_type='message.delta',
                                                      execution={'admission_id': '0' * 32})
        elif change == 'stale-writer':
            store.runtime.begin_epoch(instance_id='new-owner')
        elif change == 'settled':
            store.admissions.settle(epoch=owner.epoch, admission_id=row['admission_id'], generation=row['generation'],
                                    outcome='completed', result={'final_response': 'private reply'})
        elif change == 'replaced':
            owner.sessions['s'] = LiveSession(owner.sessions['s'].source, 'alternate')
        elif change == 'retired':
            owner.retiring = True
        assert not await turn.published_delta()
        with proof.holder._read_ctx() as conn:
            assert conn.execute('SELECT count(*) FROM session_admission_reply_phases').fetchone()[0] == 0


@pytest.mark.asyncio
async def test_fresh_turn_after_reader_reopen_cannot_duplicate_or_reorder_existing_markers(tmp_path, monkeypatch):
    store, owner = _authority(tmp_path, monkeypatch)
    with store:
        proof = phases.IsolatedReplyPhases(owner)
        link = _connection(owner)
        row = claim(store, owner, link)
        delta(owner, row)
        first = phases.ReplyPhaseTurn(proof, REF, row)
        second = phases.ReplyPhaseTurn(proof, REF, row)
        assert sorted(await asyncio.gather(first.published_delta(), second.published_delta())) == [False, True]
        tool(store, row, 'tool_started')
        tool(store, row, 'tool_completed')
        assert await save(second)
        assert [e['after_sequence'] for e in (await read(proof, link, row))['events']] == [256, 258]
        assert [e['sequence'] for e in await v2(link, row)] == [128, 256, 257, 258]
        proof.holder._execute_write(lambda conn: conn.execute(
            "UPDATE session_admission_reply_phases SET binding='broken' WHERE kind='text_started'"))
        assert await read(proof, link, row) is None


@pytest.mark.asyncio
async def test_rejected_optional_write_does_not_mark_the_prompt_terminal(tmp_path, monkeypatch):
    store, owner = _authority(tmp_path, monkeypatch)
    with store:
        proof = phases.IsolatedReplyPhases(owner)
        link = _connection(owner)
        row = claim(store, owner, link)
        turn = phases.ReplyPhaseTurn(proof, REF, row)

        def failed(*args):
            raise OSError('synthetic failure')

        monkeypatch.setattr(turn, '_write', failed)
        assert not await save(turn)
        assert await read(proof, link, row) is None
        assert [e['sequence'] for e in await v2(link, row)] == [128, 256]
        assert (await _call(link, 'prompt.receipt', admission_id=row['admission_id']))['result']['status'] == 'started'


@pytest.mark.asyncio
async def test_before_save_losing_the_database_race_to_settlement_does_not_backfill(tmp_path, monkeypatch):
    store, owner = _authority(tmp_path, monkeypatch)
    with store:
        proof = phases.IsolatedReplyPhases(owner)
        link = _connection(owner)
        row = claim(store, owner, link)
        turn = phases.ReplyPhaseTurn(proof, REF, row)
        original = turn._write
        started, proceed = Event(), Event()

        def pause(*args):
            started.set()
            assert proceed.wait(5)
            return original(*args)

        monkeypatch.setattr(turn, '_write', pause)
        pending = asyncio.create_task(save(turn))
        try:
            assert await asyncio.to_thread(started.wait, 3)
            store.admissions.settle(epoch=owner.epoch, admission_id=row['admission_id'], generation=row['generation'],
                                    outcome='completed', result={'final_response': 'private reply'})
        finally:
            proceed.set()
        assert not await pending
        assert await read(proof, link, row) is None
        assert [e['sequence'] for e in await v2(link, row)] == [128, 256, 384]


@pytest.mark.asyncio
async def test_unknown_is_not_a_successful_receipt_or_an_active_stream(tmp_path, monkeypatch):
    store, owner = _authority(tmp_path, monkeypatch)
    with store:
        proof = phases.IsolatedReplyPhases(owner)
        link = _connection(owner)
        row = claim(store, owner, link)
        assert await save(phases.ReplyPhaseTurn(proof, REF, row))
        assert await read(proof, link, row) is not None
        store.admissions.mark_unknown(epoch=owner.epoch, admission_id=row['admission_id'], generation=row['generation'])
        assert await read(proof, link, row) is None
        assert (await v2(link, row))[-1]['kind'] == 'unknown'
