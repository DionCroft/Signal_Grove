"""Opt-in exact clarification. Real gateway waits and in-memory Webapp tickets, synthetic questions only."""
import asyncio
from contextlib import asynccontextmanager
from hashlib import sha256
import json
import re
from types import SimpleNamespace

import pytest

from approval import clarify_gateway as native
from gateway.session_controls import AuthorityConnection
from hermes_0236_approval_outcome_fixture import _attach, _held
from hermes_0236_private_idle_fixture import _socket, _ticket


CURRENT = 'clarify.current'
ANSWER = 'clarify.respond_exact'
PID = 'abc1234def'
QUESTION = 'Which colour should the synthetic sketch use?'
TEXT = 'Use green.\n绿色'


def _scope(t):
    return dict(session_id=t.sid, execution_generation=t.generation, prompt_id=PID)


@asynccontextmanager
async def _question(t, *, choices=None, multi=False, timeout=12, begin=True):
    item = native.register(PID, t.route, QUESTION, choices, multi_select=multi)
    task = None
    try:
        t.authority.register_clarify(t.sid, t.generation, item, timeout_s=12)
        if begin:
            task = asyncio.create_task(asyncio.to_thread(native.wait_for_response, PID, timeout))
            for _ in range(200):
                if hasattr(item, '_wait_deadline'):
                    break
                await asyncio.sleep(0.01)
            assert hasattr(item, '_wait_deadline')
        yield item, task
    finally:
        native.clear_session(t.route)
        if task is not None:
            item.event.set()
            await asyncio.wait_for(task, 3)


async def _review(rpc, scope):
    result = (await rpc(CURRENT, **scope))['result']
    token = result['review_id']
    assert re.fullmatch('[0-9a-f]{32}', token)
    assert result == dict(scope, status='pending', review_id=token,
                          question_sha256=sha256(QUESTION.encode()).hexdigest())
    return token


async def _unavailable(rpc, method, scope, **fields):
    response = await rpc(method, **scope, **fields)
    assert response.get('result') == dict(scope, status='unavailable'), response


@pytest.mark.asyncio
async def test_reconnect_uses_exact_reviewer_and_retires_one_prompt_only(tmp_path, monkeypatch):
    async with _held(tmp_path, monkeypatch) as t, _question(t) as (item, task):
        scope = _scope(t)
        async with _socket(t.app, _ticket(t.authority)) as rpc:
            describe = (await rpc('runtime.describe'))['result']
            assert 'clarify-exact-v1' in describe['capabilities']
            assert 'error' in await rpc(CURRENT, **scope)
            snapshot = (await rpc('session.resume', session_id=t.sid, omit_messages=True))['result']
            question, = snapshot['prompts']
            assert question['kind'] == 'clarify' and question['question'] == QUESTION
            assert question['choices'] == [] and question['multi_select'] is False
            first = await _review(rpc, scope)
            assert not item.event.is_set()
        async with _socket(t.app, _ticket(t.authority)) as rpc:
            await _attach(rpc, t.sid)
            await _unavailable(rpc, ANSWER, scope, review_id=first, answer=TEXT)
            marker = t.live.event_stream.watermark()
            old = await _review(rpc, scope)
            fresh = await _review(rpc, scope)
            assert first != old != fresh and not item.event.is_set()
            assert marker == t.live.event_stream.watermark()
            await _unavailable(rpc, ANSWER, scope, review_id=old, answer=TEXT)
            assert not item.event.is_set()
            accepted = await _review(rpc, scope)
            reply = await rpc(ANSWER, **scope, review_id=accepted, answer=TEXT)
            assert reply.get('result') == dict(scope, status='resolved'), reply
            assert await asyncio.wait_for(task, 3) == TEXT
            await _unavailable(rpc, ANSWER, scope, review_id=accepted, answer='Duplicate')
            await _unavailable(rpc, CURRENT, scope)
            replay = (await rpc('session.events.since', session_id=t.sid, replay_epoch=marker[0],
                                last_sequence=marker[1]))['result']
            closed = [r for r in replay['events'] if r['type'] == 'clarify.settled']
            assert [r['payload'] for r in closed] == [dict(prompt_id=PID, execution_generation=t.generation)]
            assert 'Use green.' not in json.dumps(replay) and accepted not in json.dumps(replay)
            assert QUESTION not in json.dumps(closed)
            await t.finish()
            query = t.scope(PID)
            del query['prompt_id']
            result = (await rpc('approval.outcome', **query))['result']
            assert result == {**query, 'status': 'unknown', 'decisions': []}


@pytest.mark.asyncio
async def test_malformed_input_and_changed_owner_do_not_answer(tmp_path, monkeypatch):
    async with _held(tmp_path, monkeypatch) as t, _question(t) as (item, task):
        scope = _scope(t)
        async with _socket(t.app, _ticket(t.authority)) as rpc:
            await _attach(rpc, t.sid)
            key = await _review(rpc, scope)
            for patch in (dict(profile='other'), dict(prompt_id=PID.upper()), dict(execution_generation=True),
                          dict(execution_generation=0), dict(session_id='absent'), dict(review_id='secret')):
                result = await rpc(CURRENT, **{**scope, **patch})
                assert 'error' in result and QUESTION not in json.dumps(result) and key not in json.dumps(result)
            for raw in (None, 1, '', '   ', '\x00cancelled', '\x00skipped', 'a\tb', 'a\rb', 'x' * 4097, 'é' * 2049):
                result = await rpc(ANSWER, **scope, review_id=key, answer=raw)
                assert 'error' in result and key not in json.dumps(result)
            await _unavailable(rpc, CURRENT, dict(scope, execution_generation=t.generation + 1))
            await _unavailable(rpc, CURRENT, dict(scope, prompt_id='a' * 10))
            assert not item.event.is_set()
            token = await _review(rpc, scope)
            exact = 'é' * 2048
            assert (await rpc(ANSWER, **scope, review_id=token, answer=exact))['result']['status'] == 'resolved'
            assert await asyncio.wait_for(task, 3) == exact
            await t.finish()


@pytest.mark.asyncio
@pytest.mark.parametrize('mode', ['withdrawn', 'wait-timeout', 'stopped', 'changed', 'duplicate', 'foreign',
                                  'changed-route', 'replaced', 'clock-expired', 'changed-generation'])
async def test_old_review_never_consumes_a_replacement(tmp_path, monkeypatch, mode):
    async with _held(tmp_path, monkeypatch) as t, _question(t) as (item, task):
        scope = _scope(t)
        async with _socket(t.app, _ticket(t.authority)) as rpc:
            await _attach(rpc, t.sid)
            token = await _review(rpc, scope)
            other = None
            try:
                if mode == 'withdrawn':
                    assert native.clear_session(t.route) == 1
                    assert await asyncio.wait_for(task, 3) == native.CANCELLED
                elif mode == 'wait-timeout':
                    item._wait_deadline = 0
                elif mode == 'stopped':
                    t.authority.pending_stops[t.sid] = True
                elif mode == 'changed':
                    t.live.controls.pending[PID][1]['question'] = 'A different question'
                elif mode == 'duplicate':
                    t.authority.register_clarify(t.sid, t.generation, item)
                elif mode == 'foreign':
                    other = native.register(PID, 'different-route', QUESTION, None)
                elif mode == 'changed-route':
                    item.session_key = 'other'
                elif mode == 'replaced':
                    assert native.clear_session(t.route) == 1
                    assert await asyncio.wait_for(task, 3) == native.CANCELLED
                    other = native.register(PID, t.route, QUESTION, None)
                    t.authority.register_clarify(t.sid, t.generation, other)
                    # A second waiting thread on the same ID would not remove the ambiguity.
                    other._wait_deadline = None
                elif mode == 'clock-expired':
                    from gateway import session_exact_clarify
                    monkeypatch.setattr(session_exact_clarify, 'time', SimpleNamespace(monotonic=lambda: 10**20))
                elif mode == 'changed-generation':
                    t.authority.executing[t.sid] += 1
                await _unavailable(rpc, ANSWER, scope, review_id=token, answer=TEXT)
                await _unavailable(rpc, CURRENT, scope)
                assert item.response in (None, native.CANCELLED)
                if other is not None:
                    assert not other.event.is_set() and other.response is None
            finally:
                t.authority.pending_stops.pop(t.sid, None)
                t.authority.executing[t.sid] = t.generation
                item.session_key = t.route
                native.clear_session('different-route')
                native.clear_session(t.route)


@pytest.mark.asyncio
async def test_no_direct_fallback_for_unready_choices_or_managed_forwarding(tmp_path, monkeypatch):
    from gateway.session_managed_worker import _prompt_frame
    async with _held(tmp_path, monkeypatch) as t, _socket(t.app, _ticket(t.authority)) as rpc:
        await _attach(rpc, t.sid)
        scope = _scope(t)
        async with _question(t, begin=False) as (item, unused):
            await _unavailable(rpc, CURRENT, scope)
            assert not item.event.is_set()
        other = 'ffffffffff'
        item = native.register(other, t.route, QUESTION, ['Green', 'Blue'], multi_select=True)
        t.authority.register_clarify(t.sid, t.generation, item)
        task = asyncio.create_task(asyncio.to_thread(native.wait_for_response, other, 5))
        try:
            for _ in range(200):
                if hasattr(item, '_wait_deadline'):
                    break
                await asyncio.sleep(0.01)
            assert hasattr(item, '_wait_deadline')
            changed = dict(scope, prompt_id=other)
            await _unavailable(rpc, CURRENT, changed)
            await _unavailable(rpc, ANSWER, changed, review_id='a'*32, answer=TEXT)
            assert not item.event.is_set()
        finally:
            native.clear_session(t.route)
            await asyncio.wait_for(task, 3)
        answers = []
        worker = SimpleNamespace(respond=lambda *args: answers.append(args))
        key = 'eeeeeeeeee'
        with t.live.event_stream.lock:
            assert _prompt_frame(t.authority, t.ref, {'generation': t.generation}, worker, dict(
                type='clarify', prompt_id=key, question=QUESTION, choices=[], multi_select=False))
        managed = dict(scope, prompt_id=key)
        await _unavailable(rpc, CURRENT, managed)
        await _unavailable(rpc, ANSWER, managed, review_id='a'*32, answer=TEXT)
        assert answers == []
        # The legacy method is unchanged for a trusted managed client.
        result = await rpc('clarify.respond', **managed, answer='legacy')
        assert result['result'] == {'status':'resolved', 'prompt_id':key}
        assert answers == [('clarify', key, 'legacy')]
        await t.finish()


@pytest.mark.asyncio
async def test_grant_signin_and_attachment_rechecked_before_answer(tmp_path, monkeypatch):
    from dataclasses import replace

    async with _held(tmp_path, monkeypatch) as t, _question(t) as (item, task):
        scope = _scope(t)
        for mode in ('grant', 'signout', 'detached', 'foreign-owner', 'profile', 'another-claim'):
            viewer = AuthorityConnection(t.authority, object(), dict(user_id='synthetic', provider='basic'))
            sub = 'synthetic-viewer'
            viewer.subscriptions[t.sid] = sub
            t.live.subscribers[sub] = viewer.actor
            epoch = t.live.event_stream.execution['authority_epoch']
            try:
                pending = await viewer.dispatch({'id':1, 'method':CURRENT, 'params':scope})
                token = pending['result']['review_id']
                if mode == 'detached':
                    viewer.subscriptions.clear()
                elif mode == 'another-claim':
                    t.live.event_stream.execution['authority_epoch'] += 1
                else:
                    fields = {
                        'grant': dict(capabilities=frozenset({'session:read','session:approve'})),
                        'signout': dict(capabilities=frozenset()),
                        'foreign-owner': dict(subject='uid:1'),
                        'profile': dict(profile_id='other'),
                    }
                    viewer.actor = replace(viewer.actor, **fields[mode])
                    t.live.subscribers[sub] = viewer.actor
                reply = await viewer.dispatch({'id': 2, 'method': ANSWER,
                                               'params': dict(scope, review_id=token, answer=TEXT)})
                if mode == 'another-claim':
                    assert reply['result'] == dict(scope, status='unavailable')
                else:
                    assert reply['error']['data']['reason'] in ('permission_denied', 'profile_mismatch', 'not_found')
                assert token not in json.dumps(reply) and 'Use green.' not in json.dumps(reply)
                assert not item.event.is_set() and native.get_pending(PID) is item
            finally:
                t.live.event_stream.execution['authority_epoch'] = epoch
                viewer.subscriptions.clear()
                t.live.subscribers.pop(sub, None)
                await viewer.close()


@pytest.mark.asyncio
async def test_two_live_reviewers_have_only_one_winner(tmp_path, monkeypatch):
    async with _held(tmp_path, monkeypatch) as t, _question(t) as (item, task):
        scope = _scope(t)
        async with _socket(t.app, _ticket(t.authority)) as a, _socket(t.app, _ticket(t.authority)) as b:
            await _attach(a, t.sid)
            await _attach(b, t.sid)
            tokens = (await _review(a, scope), await _review(b, scope))
            assert tokens[0] != tokens[1]
            results = await asyncio.gather(a(ANSWER, **scope, review_id=tokens[0], answer='green'),
                                            b(ANSWER, **scope, review_id=tokens[1], answer='blue'))
            states = [r['result']['status'] for r in results]
            assert sorted(states) == ['resolved','unavailable']
            assert await asyncio.wait_for(task, 3) == ('green','blue')[states.index('resolved')]
            await t.finish()


@pytest.mark.asyncio
async def test_lost_ack_stays_unconfirmed_after_reconnect(tmp_path, monkeypatch):
    from fastapi import WebSocket

    async with _held(tmp_path, monkeypatch) as t, _question(t) as (item, task):
        scope = _scope(t)
        async with _socket(t.app, _ticket(t.authority)) as rpc:
            await _attach(rpc, t.sid)
            token = await _review(rpc, scope)
            lost = asyncio.Event()
            original = WebSocket.send_text

            async def drop(socket, data):
                if json.loads(data).get('result') == dict(scope, status='resolved'):
                    assert not lost.is_set()
                    lost.set()
                    return
                await original(socket, data)

            with monkeypatch.context() as patch:
                patch.setattr(WebSocket, 'send_text', drop)
                pending = asyncio.create_task(rpc(ANSWER, **scope, review_id=token, answer=TEXT))
                try:
                    await asyncio.wait_for(lost.wait(), 3)
                    assert not pending.done()
                finally:
                    pending.cancel()
                    await asyncio.gather(pending, return_exceptions=True)
        assert await asyncio.wait_for(task, 3) == TEXT
        async with _socket(t.app, _ticket(t.authority)) as rpc:
            snapshot = (await rpc('session.resume', session_id=t.sid, omit_messages=True))['result']
            assert not snapshot['prompts'] and 'Use green.' not in json.dumps(snapshot)
            await _unavailable(rpc, CURRENT, scope)
            await t.finish()
            holder = t.authority.persistence.admissions._store.holder()
            with holder._read_ctx() as conn:
                rows = conn.execute('SELECT COUNT(*) FROM state_meta WHERE value LIKE ? OR value LIKE ?',
                                    ('%Use green.%', '%' + token + '%')).fetchone()
                assert rows[0] == 0


@pytest.mark.asyncio
async def test_native_timeout_and_unanswered_replay_are_unavailable(tmp_path, monkeypatch):
    async with _held(tmp_path, monkeypatch) as t, _socket(t.app, _ticket(t.authority)) as rpc:
        await _attach(rpc, t.sid)
        async with _question(t, timeout=0.15) as (item, task):
            assert await asyncio.wait_for(task, 3) is None
            assert item.event.is_set() and item.response is None and PID in t.live.controls.pending
            cursor = t.live.event_stream.watermark()
            await _unavailable(rpc, CURRENT, _scope(t))
            assert cursor == t.live.event_stream.watermark() and PID in t.live.controls.pending
        await t.finish()


@pytest.mark.asyncio
async def test_review_itself_expires_even_if_native_wait_is_still_active(tmp_path, monkeypatch):
    async with _held(tmp_path, monkeypatch) as t, _question(t) as (item, task):
        viewer = AuthorityConnection(t.authority, object(), dict(user_id='synthetic', provider='basic'))
        sub = 'expiry-viewer'
        viewer.subscriptions[t.sid] = sub
        t.live.subscribers[sub] = viewer.actor
        scope = _scope(t)
        try:
            pending = await viewer.dispatch({'id': 1, 'method': CURRENT, 'params': scope})
            token = pending['result']['review_id']
            binding, current, deadline = viewer._clarification_review
            assert token == current and deadline > 0
            viewer._clarification_review = (binding, current, 0)
            result = await viewer.dispatch({'id': 2, 'method': ANSWER,
                                            'params': dict(scope, review_id=token, answer=TEXT)})
            assert result['result'] == dict(scope, status='unavailable')
            assert native.get_pending(PID) is item and not task.done()
        finally:
            viewer.subscriptions.clear()
            t.live.subscribers.pop(sub, None)
            await viewer.close()
