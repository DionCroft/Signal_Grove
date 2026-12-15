"""Hermes 0.23.6, bounded outcome overlay. Synthetic one-use tickets and native approval waits only."""
import asyncio
from contextlib import asynccontextmanager
import json
import re
from types import SimpleNamespace

import pytest

from approval import gate
from hermes_0236_approval_reconnect_fixture import _lose_ack, _register
from hermes_0236_private_idle_fixture import _isolated_webapp, _private_dm, _socket, _ticket
from gateway.session_contract import Submission
from persistence.authority.approval_witness import PREFIX
from persistence_assembly import close_stores_under


@asynccontextmanager
async def _held(tmp_path, monkeypatch):
    started, release = asyncio.Event(), asyncio.Event()
    waiters = []
    route = pump = None
    try:
        authority, actor, ref, turns = await _private_dm(tmp_path, monkeypatch)
        app = _isolated_webapp(authority, monkeypatch)
        monkeypatch.setattr('gateway.session_local_inventory.session_inventory', lambda *_: {})
        original = authority.runner._handle_message

        async def hold(event):
            started.set()
            await asyncio.wait_for(release.wait(), 20)
            return await original(event)

        monkeypatch.setattr(authority.runner, '_handle_message', hold)
        receipt = await authority.submit(actor, Submission(
            'decision-outcome-synthetic', ref, {'text': 'Synthetic choice check'}, 'queue'))
        await asyncio.wait_for(started.wait(), 5)
        sid = ref.session_id
        live = authority.sessions[sid]
        route, pump = live.route, live.task
        generation = authority._handle(ref).execution_generation

        async def register():
            return await _register(authority, sid, generation, route, waiters)

        async def finish():
            release.set()
            await asyncio.wait_for(asyncio.shield(pump), 5)
            assert turns == ['Synthetic choice check']
            records = authority.persistence.admissions.list(session_id=sid, pending_only=False)
            assert len(records) == 1 and records[0].outcome == 'completed'

        def scope(pid):
            return dict(session_id=sid, admission_id=receipt.admission_id, prompt_id=pid,
                        authority_epoch=authority.epoch, execution_generation=generation)

        yield SimpleNamespace(authority=authority, app=app, sid=sid, live=live, route=route,
                              waiters=waiters, register=register, finish=finish, scope=scope,
                              generation=generation, actor=actor, ref=ref)
    finally:
        if route is not None:
            gate.unregister_gateway_notify(route)
        release.set()
        if waiters:
            await asyncio.wait_for(asyncio.gather(*waiters, return_exceptions=True), 5)
        if pump is not None and not pump.done():
            await asyncio.wait_for(asyncio.shield(pump), 5)
        close_stores_under(tmp_path)


async def _attach(rpc, sid):
    descriptor = (await rpc('runtime.describe'))['result']
    assert 'approval-outcome-v1' in descriptor['capabilities']
    assert 'result' in await rpc('session.resume', session_id=sid, omit_messages=True)


async def _assert_read(rpc, scope, choice=None):
    reply = await rpc('approval.outcome', **scope)
    expected = dict(scope, status='unknown') if choice is None else dict(scope, status='confirmed', choice=choice)
    assert reply.get('result') == expected, reply
    if choice is not None:
        await _assert_list(rpc, scope, [(scope['prompt_id'], choice)])


async def _assert_list(rpc, scope, expected):
    claim = {k:v for k,v in scope.items() if k != 'prompt_id'}
    reply = await rpc('approval.outcome', **claim)
    rows = [dict(prompt_id=pid, choice=c) for pid, c in expected]
    assert reply.get('result') == dict(claim, status='confirmed' if rows else 'unknown', decisions=rows), reply


@pytest.mark.asyncio
@pytest.mark.parametrize('choice', ['once', 'deny'])
async def test_exact_winner_after_lost_ack_and_owner_restart(tmp_path, monkeypatch, choice):
    async with _held(tmp_path, monkeypatch) as t:
        old = await t.register()
        gate.unregister_gateway_notify(t.route)
        assert (await asyncio.wait_for(t.waiters[0], 5))['cancelled']
        new = await t.register()
        scope = t.scope(new)
        async with _socket(t.app, _ticket(t.authority)) as rpc:
            detached = await rpc('approval.outcome', **scope)
            assert detached['error']['data']['reason'] == 'not_found'
            await _attach(rpc, t.sid)
            await _assert_read(rpc, scope)
            await _lose_ack(rpc, t.sid, t.generation, new, choice, monkeypatch)
        assert (await asyncio.wait_for(t.waiters[1], 5))['choice'] == choice
        async with _socket(t.app, _ticket(t.authority)) as rpc:
            await _attach(rpc, t.sid)
            await _assert_read(rpc, scope)
            await t.finish()
            before = t.live.event_stream.watermark()
            await _assert_read(rpc, scope, choice)
            await _assert_read(rpc, scope, choice)
            await _assert_read(rpc, t.scope(old))
            assert before == t.live.event_stream.watermark()
            for changes in (dict(prompt_id='f' * 32), dict(admission_id='b' * 32),
                            dict(authority_epoch=t.authority.epoch + 1), dict(execution_generation=t.generation + 1)):
                await _assert_read(rpc, {**scope, **changes})
            for changes in (dict(choice='once'), dict(profile='foreign'), dict(authority_epoch=True),
                            dict(execution_generation=0), dict(prompt_id='')):
                assert 'error' in await rpc('approval.outcome', **{**scope, **changes})
            assert 'error' in await rpc('approval.outcome', **{**scope, 'session_id': 'absent'})
        holder = t.authority.persistence.admissions._store.holder()
        with holder._read_ctx() as conn:
            items = conn.execute('SELECT value FROM state_meta WHERE key GLOB ?', (PREFIX+'*',)).fetchall()
            assert len(items) == 1
            pairs = json.loads(items[0][0])
            assert len(pairs) == 1 and pairs[0][0] == new and re.fullmatch(r'[a-f0-9]{64}', pairs[0][1])
        # Fresh authority, new epoch, closed and reopened SQLite handle and new browser ticket.
        from gateway.session_cron import unbind_owner
        t.authority.retired = True
        unbind_owner(t.authority)
        close_stores_under(tmp_path)
        authority, actor, ref, turns = await _private_dm(tmp_path, monkeypatch)
        assert ref.session_id == t.sid and authority.epoch > scope['authority_epoch']
        app = _isolated_webapp(authority, monkeypatch)
        async with _socket(app, _ticket(authority)) as rpc:
            await _attach(rpc, t.sid)
            await _assert_read(rpc, scope, choice)
            await _assert_list(rpc, {**scope, 'authority_epoch': authority.epoch}, [])
            assert not turns


@pytest.mark.asyncio
@pytest.mark.parametrize('mode', ['withdrawn', 'duplicate', 'missing-observer', 'external', 'interrupted',
                                  'write-failed', 'legacy', 'foreign-id', 'managed'])
async def test_ambiguous_missing_or_cancelled_is_unknown(tmp_path, monkeypatch, mode):
    from gateway.session_managed_worker import _prompt_frame
    from approval import gateway_wait

    async with _held(tmp_path, monkeypatch) as t:
        if mode == 'interrupted':
            original = gateway_wait._poll_event

            def interrupt_after_answer(*args, **kwargs):
                assert original(*args, **kwargs) == 'set'
                return 'interrupted'

            monkeypatch.setattr(gateway_wait, '_poll_event', interrupt_after_answer)
        if mode == 'legacy':
            # A real terminal result written by an older runner has no outcome projection.
            monkeypatch.setattr('persistence.sqlite.authority._approval_outcome.record', lambda *args: None)
        if mode == 'write-failed':
            holder = t.authority.persistence.admissions._store.holder()
            holder._execute_write(lambda conn: conn.execute(
                "CREATE TRIGGER drop_projection BEFORE INSERT ON state_meta "
                "WHEN NEW.key GLOB 'gateway.approval.outcome.v1.*' BEGIN SELECT RAISE(ABORT,'synthetic'); END"))
        if mode == 'foreign-id':
            original = gateway_wait._ApprovalEntry

            def supplied(data):
                return original({**data, 'request_id': 'a' * 32})

            monkeypatch.setattr(gateway_wait, '_ApprovalEntry', supplied)
        if mode == 'managed':
            answers = []
            pid = 'b' * 32
            worker = SimpleNamespace(respond=lambda *args: answers.append(args))
            with t.live.event_stream.lock:
                assert _prompt_frame(t.authority, t.ref, {'generation': t.generation}, worker, {
                    'type': 'approval', 'data': dict(request_id=pid, command='', description='Review',
                                                     allow_session=False, allow_permanent=False)})
        else:
            pid = await t.register()
        scope = t.scope(pid)
        async with _socket(t.app, _ticket(t.authority)) as rpc:
            await _attach(rpc, t.sid)
            if mode == 'duplicate':
                record = gate.list_gateway_approvals(t.route)[0]
                t.authority.register_approval(t.sid, t.generation, t.route, record)
            if mode == 'missing-observer':
                with gate._lock:
                    gate._entry_for_request(t.route, pid).observers.clear()
            if mode == 'external':
                assert gate.resolve_gateway_approval(t.route, 'deny', request_id=pid) == 1
            elif mode == 'withdrawn':
                assert gate.withdraw_gateway_approval(t.route, pid, 'synthetic withdrawal')
            else:
                await _lose_ack(rpc, t.sid, t.generation, pid, 'once', monkeypatch)
            if mode == 'managed':
                assert answers == [('approval', pid, 'once')]
            else:
                observed = await asyncio.wait_for(t.waiters[0], 5)
                if mode == 'interrupted':
                    assert observed['cancelled'] and observed['choice'] == 'deny'
                elif mode == 'withdrawn':
                    assert observed['cancelled'] and observed['choice'] is None
                else:
                    assert observed['choice'] == ('deny' if mode == 'external' else 'once')
            await t.finish()
            await _assert_read(rpc, scope)
            await _assert_list(rpc, scope, [])
        holder = t.authority.persistence.admissions._store.holder()
        with holder._read_ctx() as conn:
            assert conn.execute('SELECT COUNT(*) FROM state_meta WHERE key GLOB ?', (PREFIX+'*',)).fetchone()[0] == 0


@pytest.mark.asyncio
async def test_two_decisions_without_text_then_corruption_revocation_and_deletion(tmp_path, monkeypatch):
    from gateway.session_controls import AuthorityConnection
    from persistence.sqlite.conversation._store.retirement import retire_terminal_receipts

    async with _held(tmp_path, monkeypatch) as t:
        async with _socket(t.app, _ticket(t.authority)) as rpc:
            await _attach(rpc, t.sid)
            confirmed = []
            for choice in ('once', 'deny'):
                pid = await t.register()
                result = await rpc('approval.respond', session_id=t.sid, execution_generation=t.generation,
                                   prompt_id=pid, choice=choice)
                assert result['result'] == {'status': 'resolved', 'prompt_id': pid}
                assert (await asyncio.wait_for(t.waiters[-1], 5))['choice'] == choice
                confirmed.append((pid, choice))
            await t.finish()
            scope = t.scope(pid)
            await _assert_list(rpc, scope, confirmed)
            t.live.settling[scope['admission_id']] = {}
            try:
                await _assert_list(rpc, scope, [])
            finally:
                t.live.settling.pop(scope['admission_id'])
            await _assert_list(rpc, scope, confirmed)

            # A synthetic owner viewer missing the approve grant cannot read a choice.
            viewer = AuthorityConnection(t.authority, object(), dict(
                user_id=t.actor.subject, provider='local', capabilities=['session:read', 'session:submit']))
            try:
                viewer.subscriptions[t.sid] = object()
                t.live.subscribers['approval-check'] = viewer.actor
                denied = await viewer.dispatch({'id': 1, 'method': 'approval.outcome', 'params': scope})
                assert denied['error']['data']['reason'] == 'permission_denied'
            finally:
                viewer.subscriptions.clear()
                t.live.subscribers.pop('approval-check', None)
                await viewer.close()
            repo = t.authority.persistence.admissions
            query = {k:v for k,v in scope.items() if k != 'prompt_id'}
            reader = dict(profile_id=t.ref.profile_id, principal_id=t.actor.subject,
                          current_epoch=t.authority.epoch, **query)
            assert list(repo.approval_outcome(**reader)) == confirmed
            for patch in (dict(profile_id='foreign'), dict(principal_id='uid:0'), dict(session_id='absent'),
                          dict(current_epoch=t.authority.epoch + 1)):
                assert repo.approval_outcome(**{**reader, **patch}) is None
            holder = repo._store.holder()
            with holder._read_ctx() as conn:
                key, raw = conn.execute('SELECT key,value FROM state_meta WHERE key GLOB ?', (PREFIX+'*',)).fetchone()
            for damaged in ('[', '[]', 'x' * 1800, json.dumps(json.loads(raw) * 2),
                            json.dumps([[pid,'0' * 64]])):
                holder._execute_write(lambda conn: conn.execute('UPDATE state_meta SET value=? WHERE key=?',
                                                               (damaged, key)))
                await _assert_list(rpc, scope, [])
            holder._execute_write(lambda conn: conn.execute('UPDATE state_meta SET value=? WHERE key=?', (raw,key)))
            await _assert_list(rpc, scope, confirmed)
            holder._execute_write(lambda conn: conn.execute(
                "DELETE FROM session_admission_activity WHERE admission_id=? AND kind='claimed'", (scope['admission_id'],)))
            await _assert_list(rpc, scope, [])
        holder._execute_write(lambda conn: retire_terminal_receipts(conn, [t.sid], media_root=tmp_path))
        with holder._read_ctx() as conn:
            assert conn.execute('SELECT COUNT(*) FROM state_meta WHERE key GLOB ?', (PREFIX+'*',)).fetchone()[0] == 0


def test_bounded_retention_and_transaction_rollback():
    import sqlite3
    from persistence.authority.approval_witness import MAX_ANSWERS, MAX_TURNS, settling, key
    from persistence.sqlite.authority._approval_outcome import record

    conn = sqlite3.connect(':memory:')
    conn.execute('CREATE TABLE state_meta(key TEXT PRIMARY KEY,value TEXT)')
    try:
        row = dict(generation=7, owner_epoch=4, principal_id='uid:44333', target_session_id='synthetic',
                   intent='queue', status='started')
        decisions = [(f'{n:032x}', 'deny') for n in range(MAX_ANSWERS)]
        for index in range(1, MAX_TURNS + 3):
            row.update(seq=index, admission_id=f'{index:032x}')
            conn.execute('BEGIN')
            with settling('profile', row, decisions):
                record(conn, row, 'completed')
            if index == MAX_TURNS + 2:
                conn.rollback()
            else:
                conn.commit()
        keys = [r[0] for r in conn.execute('SELECT key FROM state_meta ORDER BY key')]
        assert keys == [key(dict(seq=i, admission_id=f'{i:032x}')) for i in range(2,MAX_TURNS+2)]
        for extra in ([*decisions, ('d'*32, 'once')], [decisions[0],decisions[0]]):
            with settling('profile', row, extra):
                record(conn, row, 'completed')
        with settling('profile', row, decisions):
            record(conn, row, 'failed')
            record(conn, row, 'interrupted')
        assert [r[0] for r in conn.execute('SELECT key FROM state_meta ORDER BY key')] == keys
    finally:
        conn.close()



@pytest.mark.asyncio
async def test_two_authorized_viewers_race_and_only_winning_choice_is_reported(tmp_path, monkeypatch):
    async with _held(tmp_path, monkeypatch) as t:
        pid = await t.register()
        async with _socket(t.app, _ticket(t.authority)) as first, _socket(t.app, _ticket(t.authority)) as second:
            await _attach(first, t.sid)
            await _attach(second, t.sid)
            key = dict(session_id=t.sid, execution_generation=t.generation, prompt_id=pid)
            replies = await asyncio.gather(first('approval.respond', **key, choice='once'),
                                           second('approval.respond', **key, choice='deny'))
            statuses = [reply['result']['status'] for reply in replies]
            assert sorted(statuses) == ['already_resolved', 'resolved']
            choice = ('once', 'deny')[statuses.index('resolved')]
            assert (await asyncio.wait_for(t.waiters[0], 5))['choice'] == choice
            await t.finish()
            await _assert_read(first, t.scope(pid), choice)
            await _assert_read(second, t.scope(pid), choice)


@pytest.mark.asyncio
async def test_cannot_read_across_detachment_during_storage_lookup(tmp_path, monkeypatch):
    import threading
    from gateway.session_controls import AuthorityConnection

    async with _held(tmp_path, monkeypatch) as t:
        pid = await t.register()
        async with _socket(t.app, _ticket(t.authority)) as rpc:
            await _attach(rpc, t.sid)
            await _lose_ack(rpc, t.sid, t.generation, pid, 'deny', monkeypatch)
            assert (await asyncio.wait_for(t.waiters[0], 5))['choice'] == 'deny'
            await t.finish()
            await _assert_list(rpc, t.scope(pid), [(pid, 'deny')])
        viewer = AuthorityConnection(t.authority, object(), dict(user_id='synthetic-owner', provider='basic'))
        viewer.subscriptions[t.sid] = object()
        t.live.subscribers['read-test'] = viewer.actor
        entered, release = threading.Event(), threading.Event()
        repo = t.authority.persistence.admissions
        original = type(repo).approval_outcome

        def delayed(self, **scope):
            rows = original(self, **scope)
            entered.set()
            assert release.wait(5)
            return rows

        monkeypatch.setattr(type(repo), 'approval_outcome', delayed)
        task = asyncio.create_task(viewer.dispatch({'id': 2, 'method': 'approval.outcome', 'params': t.scope(pid)}))
        try:
            assert await asyncio.to_thread(entered.wait, 3)
            viewer.subscriptions.clear()
            release.set()
            result = await asyncio.wait_for(task, 5)
            assert result['error']['data']['reason'] == 'not_found' and 'result' not in result
        finally:
            release.set()
            viewer.subscriptions.clear()
            t.live.subscribers.pop('read-test', None)
            await asyncio.gather(task, return_exceptions=True)
            await viewer.close()
