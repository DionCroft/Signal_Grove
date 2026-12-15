"""Isolated, SHA-pinned 0.23.6 routing. Synthetic tickets, SQLite homes and worker frames only."""
import asyncio
from dataclasses import replace
from hashlib import sha256
import json
from pathlib import Path
from threading import Event
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest

from gateway import session_managed_worker as worker, session_reply_phases as phases
from gateway.session_authority import admission_row
from gateway.session_cron import unbind_owner
from persistence_assembly import close_stores_under
from hermes_0236_approval_outcome_fixture import _attach, _held
from hermes_0236_private_idle_fixture import _isolated_webapp, _private_dm, _socket, _ticket
from hermes_0236_reply_phases_fixture import REF, _authority, _call, _connection, claim, delta, v2


def test_deployed_sources_are_exact_and_observer_matches_standalone_source():
    import gateway.session_controls
    import tui_gateway.contracts.canonical
    native = Path(__file__).parent
    manifest = json.loads((native / 'hermes-0.23.6-reply-phases.preimages.json').read_bytes())
    for module in (phases, worker, gateway.session_controls, tui_gateway.contracts.canonical):
        key = module.__name__.replace('.', '/') + '.py'
        assert sha256(Path(module.__file__).read_bytes()).hexdigest() == manifest[key]['candidate_sha256']
    assert Path(phases.__file__).read_bytes() == (native / 'admission_reply_phases.py').read_bytes()


async def _query(link, row, **extra):
    return await _call(link, phases.METHOD, admission_id=row['admission_id'], **extra)


async def _described(link):
    result = await link.dispatch({'id': 1, 'method': 'runtime.describe', 'params': {}})
    return phases.CAPABILITY in result['result']['capabilities']


def _link(owner, monkeypatch):
    link = _connection(owner)
    owner.sessions['s'].subscribers[link.subscriptions['s']] = link.actor
    monkeypatch.setattr('gateway.session_worker_reservation.owner_worker_subject', lambda: link.actor.subject)
    return link


def _has_table(owner):
    holder = owner.persistence.admissions._store.holder()
    with holder._read_ctx() as conn:
        return conn.execute("SELECT count(*) FROM sqlite_master "
                            "WHERE name='session_admission_reply_phases'").fetchone()[0] == 1


@pytest.mark.asyncio
async def test_ticketed_gateway_attachment_and_replay_across_a_second_device(tmp_path, monkeypatch):
    async with _held(tmp_path, monkeypatch) as t:
        authority = t.authority
        row, = authority.persistence.admissions.list(session_id=t.sid, pending_only=False)
        params = dict(session_id=t.sid, admission_id=row.admission_id)
        async with _socket(t.app, _ticket(authority)) as first:
            await _attach(first, t.sid)
            assert phases.CAPABILITY not in (await first('runtime.describe'))['result']['capabilities']
            assert 'error' in await first(phases.METHOD, **params)
            assert not _has_table(authority)
            assert await phases.install_managed(authority)
            assert phases.CAPABILITY in (await first('runtime.describe'))['result']['capabilities']
            assert (await first(phases.METHOD, **params))['result'] == {'phases': None}
            turn = phases.managed_turn(authority, t.ref, admission_row(row))
            marker = turn.before_delta('fixture delta')
            assert marker
            authority.publish_execution(t.sid, row.generation, 'message.delta', {'text': 'fixture delta'})
            assert await turn.published_delta(since=marker)
            before = t.live.event_stream.watermark()
            result = (await first(phases.METHOD, **params))['result']
            assert before == t.live.event_stream.watermark()
            assert set(result) == {'phases'} and 'fixture delta' not in json.dumps(result)
            event, = result['phases']['events']
            assert event == {'event_id': f'{row.admission_id}:2:text_started', 'kind': 'text_started',
                             'after_sequence': 256, 'recorded_at_ms': event['recorded_at_ms']}
            assert event['recorded_at_ms'] > 0
            assert result['phases']['ref'] == dict(profile_id=authority.profile_id, session_id=t.sid)
            for changes in (dict(profile='different'), dict(after=0), dict(text='forged'),
                            dict(session_id='absent'), dict(session_id=[]), dict(admission_id=3), dict(admission_id='A' * 32)):
                assert 'error' in await first(phases.METHOD, **{**params, **changes})
            assert 'absent' not in authority.sessions
        async with _socket(t.app, _ticket(authority)) as second:
            assert 'error' in await second(phases.METHOD, **params)
            await _attach(second, t.sid)
            assert (await second(phases.METHOD, **params))['result'] == result
            await t.finish()
            assert (await second(phases.METHOD, **params))['result'] == result
            receipt = (await second('prompt.receipt', **params, activity_v2_after=256))['result']
            assert [e['sequence'] for e in receipt['activity_v2']] == [384]
            assert receipt['status'] == 'terminal' and receipt['outcome'] == 'completed'
        authority.retired = True
        unbind_owner(authority)
        close_stores_under(tmp_path)
        later, _, ref, turns = await _private_dm(tmp_path, monkeypatch)
        assert ref == t.ref and later.epoch > authority.epoch
        app = _isolated_webapp(later, monkeypatch)
        async with _socket(app, _ticket(later)) as third:
            await _attach(third, t.sid)
            assert 'error' in await third(phases.METHOD, **params)
            assert await phases.install_managed(later)
            assert (await third(phases.METHOD, **params))['result'] == result
            assert not turns


@pytest.mark.asyncio
@pytest.mark.parametrize('change', ['missing_read', 'missing_submit', 'foreign', 'subscriber', 'transport',
                                    'disabled', 'epoch', 'retire'])
async def test_required_rights_rechecked_across_snapshot(tmp_path, monkeypatch, change):
    store, owner = _authority(tmp_path, monkeypatch)
    with store:
        link = _link(owner, monkeypatch)
        assert await phases.install_managed(owner)
        assert await _described(link)
        row = claim(store, owner, link)
        turn = phases.managed_turn(owner, REF, row)
        marker = turn.before_delta('private reply')
        delta(owner, row)
        assert await turn.published_delta(since=marker)
        original = owner._reply_phases._snapshot
        began, proceed = Event(), Event()

        def pause(*args):
            result = original(*args)
            assert result
            began.set()
            assert proceed.wait(5)
            return result

        monkeypatch.setattr(owner._reply_phases, '_snapshot', pause)
        pending = asyncio.create_task(_query(link, row))
        try:
            assert await asyncio.to_thread(began.wait, 3)
            if change.startswith('missing_'):
                right = 'session:' + change.removeprefix('missing_')
                link.actor = replace(link.actor, capabilities=link.actor.capabilities - {right})
                owner.sessions['s'].subscribers[link.subscriptions['s']] = link.actor
            elif change == 'subscriber':
                owner.sessions['s'].subscribers.clear()
            elif change == 'foreign':
                monkeypatch.setattr('gateway.session_worker_reservation.owner_worker_subject', lambda: 'other')
            elif change == 'transport':
                del owner.events[link.actor.transport_id]
            elif change == 'disabled':
                del owner._reply_phases
            elif change == 'epoch':
                owner.epoch += 1
            else:
                owner.retiring = True
        finally:
            proceed.set()
        assert 'error' in await pending
        assert 'error' in await _query(link, row)
        if change not in {'subscriber', 'retire'}:
            assert not await _described(link)


@pytest.mark.asyncio
async def test_explicit_install_refuses_corrupt_schema_and_does_not_adopt_sessions(tmp_path, monkeypatch):
    store, owner = _authority(tmp_path, monkeypatch)
    with store:
        link = _link(owner, monkeypatch)
        row = claim(store, owner, link)
        assert not await _described(link)
        assert 'error' in await _query(link, row, session_id='elsewhere')
        assert 'elsewhere' not in owner.sessions and not _has_table(owner)
        holder = store.admissions._store.holder()
        holder._execute_write(lambda conn: conn.execute("CREATE TABLE session_admission_reply_phases (bad TEXT)"))
        assert not await phases.install_managed(owner)
        assert not await _described(link)
        assert phases.managed_turn(owner, REF, row) is None
        assert 'error' in await _query(link, row)
        assert [e['sequence'] for e in await v2(link, row)] == [128, 256]


@pytest.mark.asyncio
async def test_already_published_or_interleaved_frames_cannot_be_reused(tmp_path, monkeypatch):
    store, owner = _authority(tmp_path, monkeypatch)
    with store:
        link = _link(owner, monkeypatch)
        row = claim(store, owner, link)
        assert await phases.install_managed(owner)
        first = owner._reply_phases
        assert await phases.install_managed(owner) and first is owner._reply_phases
        turn = phases.managed_turn(owner, REF, row)
        assert turn.before_delta('  ') is None
        delta(owner, row)
        marker = turn.before_delta('later')
        assert marker and not await turn.published_delta(since=marker)
        delta(owner, row)
        delta(owner, row)
        assert not await turn.published_delta(since=marker)
        assert (await _query(link, row))['result'] == {'phases': None}
        assert phases.managed_turn(owner, REF, {**row, 'principal_id': 'foreign'}) is None


@pytest.mark.asyncio
@pytest.mark.parametrize('case', ['ready', 'off', 'failed_write', 'late_only', 'hidden'])
async def test_native_managed_loop_preserves_reply_and_fanout(tmp_path, monkeypatch, case):
    """Use Hermes' actual frame consumer and publisher. No child process, network or model."""
    store, owner = _authority(tmp_path, monkeypatch)
    with store:
        link = _link(owner, monkeypatch)
        row = claim(store, owner, link, hidden=case == 'hidden')
        if case != 'off':
            assert await phases.install_managed(owner)
        recorded = []
        original = phases.ReplyPhaseTurn._write

        def write(turn, *args):
            recorded.append(args[0])
            if case == 'failed_write':
                raise OSError('fixture refused')
            return original(turn, *args)

        monkeypatch.setattr(phases.ReplyPhaseTurn, '_write', write)
        frames = [dict(type='hello'), dict(type='delta', text='  ')]
        if case != 'late_only':
            frames.extend([dict(type='delta', text='first'), dict(type='delta', text='second')])
        frames.extend([dict(type='result', result={}), dict(type='delta', text='late'), dict(type='finished')])
        sent, closed = [], []
        child = SimpleNamespace(next_frame=AsyncMock(side_effect=frames), stop=Event(), secrets=[],
                                writer=SimpleNamespace(start=lambda: None), send=sent.append,
                                close=lambda: closed.append(True), control_heartbeat=None)
        process = SimpleNamespace(wait=lambda timeout: None)

        async def spawn(*args):
            owner._managed_spawning.clear()
            owner._managed_workers = {'s': child}
            return child, process

        monkeypatch.setattr('gateway.session_context_refs.managed_turn_text', AsyncMock(return_value=('fixture', None)))
        monkeypatch.setattr(worker, '_spawn_registered_worker', spawn)
        monkeypatch.setattr(worker, 'reserve_admission_worker', lambda *a, **k: dict(
            session_id='s', pid=1, birth=1, secret=None, execution_id='synthetic'))
        monkeypatch.setattr(worker, 'owner_worker_subject', lambda: 'fixture')
        monkeypatch.setattr(worker, '_bootstrap', lambda *a, **k: {'api_key': None})
        monkeypatch.setattr(worker, 'accept_result', lambda result: (dict(final_response='answer'), {}))
        monkeypatch.setattr(worker, '_settled_session_usage', lambda *a: {})
        monkeypatch.setattr(worker, '_finalize_managed_refusal', AsyncMock(return_value=None))
        original_publish = owner.publish_execution
        published = []

        def publish(*args):
            observed = original_publish(*args)
            published.append(observed)
            return observed

        monkeypatch.setattr(owner, 'publish_execution', publish)
        assert await worker.execute_managed(owner, REF, row, {}) == 'answer'
        assert len(published) == (2 if case == 'late_only' else 4) and not any(published)
        assert sent == [{'api_key': None}, {'type': 'finish'}] and closed == [True]
        assert owner.pending_results[row['admission_id']]['result']['final_response'] == 'answer'
        assert recorded == ([] if case in {'off', 'late_only'} else ['text_started'])
        if case == 'off':
            assert not _has_table(owner) and 'error' in await _query(link, row)
        else:
            events = (await _query(link, row))['result']['phases']
            if case == 'ready':
                assert [e['kind'] for e in events['events']] == ['text_started']
            else:
                assert events is None
        with owner.persistence.admissions._store.holder()._read_ctx() as conn:
            assert conn.execute("SELECT count(*) FROM session_admissions").fetchone()[0] == 1
