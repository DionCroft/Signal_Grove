"""Real approval queue, canonical replay and authenticated in-memory reconnect. Synthetic data only.

Run alongside hermes_0236_private_idle_fixture.py on the isolated 0.23.6 watch and actionable overlays.
The held turn has no model, worker, tool, executable payload, approver grant or external address.
"""
import asyncio
import json

import pytest

from approval import gate
from approval.gateway_wait import _await_gateway_decision
from gateway.session_contract import Submission
from hermes_0236_private_idle_fixture import _isolated_webapp, _private_dm, _socket, _ticket
from persistence_assembly import close_stores_under


async def _register(authority, session, generation, route, waiters):
    loop = asyncio.get_running_loop()
    notified = loop.create_future()

    def notify(entry):
        loop.call_soon_threadsafe(notified.set_result, entry)

    data = dict(command='', description='Review the synthetic item', allow_session=False, allow_permanent=False)
    gate.register_gateway_notify(route, notify)
    waiters.append(asyncio.create_task(asyncio.to_thread(_await_gateway_decision, route, notify, data)))
    published = await asyncio.wait_for(asyncio.shield(notified), 5)
    authority.register_approval(session, generation, route, published)
    return published['request_id']


async def _lose_ack(rpc, session_id, generation, request_id, choice, monkeypatch):
    """Drop the one successful RPC response before the watcher receives it, leaving events intact."""
    from fastapi import WebSocket

    original = WebSocket.send_text
    lost = asyncio.Event()

    async def send(socket, data):
        result = json.loads(data).get('result')
        if result == {'status': 'resolved', 'prompt_id': request_id}:
            assert not lost.is_set()
            lost.set()
            return
        await original(socket, data)

    with monkeypatch.context() as patch:
        patch.setattr(WebSocket, 'send_text', send)
        response = asyncio.create_task(rpc('approval.respond', session_id=session_id, prompt_id=request_id,
                                           execution_generation=generation, choice=choice))
        try:
            await asyncio.wait_for(lost.wait(), 3)
            assert not response.done()
        finally:
            response.cancel()
            await asyncio.gather(response, return_exceptions=True)


async def _since(rpc, session_id, epoch, sequence):
    result = (await rpc('session.events.since', session_id=session_id, replay_epoch=epoch,
                        last_sequence=sequence))['result']
    assert not result['snapshot_required'] and result['replay_epoch'] == epoch
    updates = [event for event in result['events'] if event['type'].startswith('approval.')]
    ids = [event['seq'] for event in updates]
    assert all(n > sequence for n in ids) and ids == sorted(set(ids))
    return updates


async def _pending(rpc, sid):
    description = (await rpc('runtime.describe'))['result']
    assert 'approval-actionable-v1' in description['capabilities']
    rows = (await rpc('approval.actionable', session_id=sid))['result']['approvals']
    for row in rows:
        assert row['choices'] == ['once', 'deny'] and not row['allow_permanent']
        assert row['description'] == 'Review the synthetic item'
    return [row['request_id'] for row in rows]


def _entry(event):
    payload = event['payload']
    return event['type'], payload['prompt_id'], payload['execution_generation']


@pytest.mark.asyncio
@pytest.mark.parametrize('choice', ['once', 'deny'])
async def test_withdrawn_approval_cannot_answer_its_same_generation_replacement(tmp_path, monkeypatch, choice):
    started, release = asyncio.Event(), asyncio.Event()
    waiters = []
    route = pump = None
    try:
        authority, actor, ref, turns = await _private_dm(tmp_path, monkeypatch)
        app = _isolated_webapp(authority, monkeypatch)
        # Avoid optional Git and update checks on resume. Keep the actual control snapshot.
        monkeypatch.setattr('gateway.session_local_inventory.session_inventory', lambda *_: {})
        recording = authority.runner._handle_message

        async def simulated_handler(event):
            started.set()
            await asyncio.wait_for(release.wait(), 25)
            return await recording(event)

        monkeypatch.setattr(authority.runner, '_handle_message', simulated_handler)
        submission = Submission('synthetic-submission', ref, {'text': 'Synthetic approval check'}, 'queue')
        receipt = await authority.submit(actor, submission)
        await asyncio.wait_for(started.wait(), 5)
        sid = ref.session_id
        live = authority.sessions[sid]
        route, pump = live.route, live.task
        generation = authority._handle(ref).execution_generation
        old = await _register(authority, sid, generation, route, waiters)
        async with _socket(app, _ticket(authority)) as rpc:
            assert await _pending(rpc, sid) == [old]
            first = (await rpc('session.resume', session_id=sid, omit_messages=True))['result']
            assert [p['prompt_id'] for p in first['prompts']] == [old]
            assert first['execution_generation'] == generation
            cursor, epoch = first['last_sequence'], first['replay_epoch']
        assert not live.subscribers

        # With no viewer attached, withdraw the native wait, then offer identical text in the same turn.
        gate.unregister_gateway_notify(route)
        cancelled = await asyncio.wait_for(waiters[0], 5)
        assert cancelled['choice'] is None and cancelled['cancelled']
        assert not gate.list_gateway_approvals(route)
        new = await _register(authority, sid, generation, route, waiters)
        assert old != new
        assert [row['request_id'] for row in gate.list_gateway_approvals(route)] == [new]

        async with _socket(app, _ticket(authority)) as rpc:
            # A monitor first lists live sessions. It must not need a viewer or an ACK to hide a revoked item.
            inventory = (await rpc('session.list', scope='live', limit=200))['result']
            assert [s['session_id'] for s in inventory['sessions']] == [sid]
            # The legacy monitor still reads the original projection, including its stale entry.
            legacy = (await rpc('approval.pending', session_id=sid))['result']['approvals']
            assert [entry['request_id'] for entry in legacy] == [old, new]
            mark = live.event_stream.watermark()
            assert await _pending(rpc, sid) == [new]
            # The same epoch-free baseline and bounded lookback as CanonicalGatewayChannel.
            baseline = (await rpc('session.events.since', session_id=sid, last_sequence=0))['result']
            assert baseline['replay_epoch'] == epoch and baseline['events'] == [] and baseline['snapshot_required']
            replay = await _since(rpc, sid, epoch, max(0, baseline['latest_seq'] - 128))
            assert ('approval.request', new, generation) in [_entry(event) for event in replay]
            assert await _pending(rpc, sid) == [new]
            assert old in live.controls.pending and mark == live.event_stream.watermark()
            assert not live.subscribers
            detached = await rpc('approval.respond', session_id=sid, prompt_id=new,
                                 execution_generation=generation, choice='once')
            assert detached['error']['data']['reason'] == 'permission_denied'
            assert not waiters[1].done()
            viewed = (await rpc('session.resume', session_id=sid, omit_messages=True))['result']
            assert [p['prompt_id'] for p in viewed['prompts']] == [new]
            assert viewed['execution_generation'] == generation
            assert await _pending(rpc, sid) == [new]
            stale = await rpc('approval.respond', session_id=sid, prompt_id=old,
                              execution_generation=generation, choice='once')
            assert stale['result'] == {'status': 'already_resolved', 'prompt_id': old}
            wrong = await rpc('approval.respond', session_id=sid, prompt_id=new,
                              execution_generation=generation + 1, choice='once')
            assert wrong['error']['data']['reason'] == 'stale_generation'
            assert not waiters[1].done()
            assert [x['request_id'] for x in gate.list_gateway_approvals(route)] == [new]
            await _lose_ack(rpc, sid, generation, new, choice, monkeypatch)

        result = await asyncio.wait_for(waiters[1], 5)
        assert result['resolved'] and result['choice'] == choice
        assert not gate.list_gateway_approvals(route)
        # Neither a dropped reply nor a second reader may cause a second submission.
        async with _socket(app, _ticket(authority)) as rpc:
            assert await _pending(rpc, sid) == []
            replay = await _since(rpc, sid, epoch, cursor)
            events = [_entry(event) for event in replay]
            assert sorted(events) == sorted([('approval.request', new, generation),
                                             ('approval.settled', old, generation),
                                             ('approval.settled', new, generation)])
            for event in replay:
                if event['type'] == 'approval.settled':
                    # This is a closure fact only. No inference about a choice or execution is possible.
                    assert set(event['payload']) == {'prompt_id', 'execution_generation'}
            assert await _since(rpc, sid, epoch, replay[-1]['seq']) == []
            current = (await rpc('prompt.receipt', session_id=sid, admission_id=receipt.admission_id))['result']
            assert current['status'] == 'started' and current['execution_generation'] == generation

        release.set()
        await asyncio.wait_for(asyncio.shield(pump), 5)
        assert turns == ['Synthetic approval check']
        async with _socket(app, _ticket(authority)) as rpc:
            settled = (await rpc('prompt.receipt', session_id=sid, admission_id=receipt.admission_id))['result']
            assert settled['outcome'] == 'completed' and settled['status'] == 'terminal'
            assert settled['execution_generation'] == generation
            assert settled['admission_id'] == receipt.admission_id
            assert not {'choice', 'approval', 'decision'}.intersection(settled)
        rows = authority.persistence.admissions.list(session_id=sid, pending_only=False)
        assert len(rows) == 1 and rows[0].outcome == 'completed'

    finally:
        if route is not None:
            gate.unregister_gateway_notify(route)
        release.set()
        if waiters:
            await asyncio.wait_for(asyncio.gather(*waiters, return_exceptions=True), 5)
        if pump is not None and not pump.done():
            await asyncio.wait_for(asyncio.shield(pump), 5)
        close_stores_under(tmp_path)


@pytest.mark.asyncio
async def test_pending_is_read_only_and_authorized_for_native_and_managed_waiters(tmp_path, monkeypatch):
    from types import SimpleNamespace
    from gateway.session_controls import AuthorityConnection
    from gateway.session_managed_worker import _prompt_frame

    started, release = asyncio.Event(), asyncio.Event()
    waiters, forwarded = [], []
    route = pump = None
    try:
        authority, actor, ref, turns = await _private_dm(tmp_path, monkeypatch)
        app = _isolated_webapp(authority, monkeypatch)
        recording = authority.runner._handle_message

        async def held(event):
            started.set()
            await asyncio.wait_for(release.wait(), 25)
            return await recording(event)

        monkeypatch.setattr(authority.runner, '_handle_message', held)
        await authority.submit(actor, Submission('other-host-check', ref, {'text': 'Read-only check'}, 'queue'))
        await asyncio.wait_for(started.wait(), 5)
        sid = ref.session_id
        live = authority.sessions[sid]
        route, pump = live.route, live.task
        generation = authority._handle(ref).execution_generation
        native = await _register(authority, sid, generation, route, waiters)
        worker = SimpleNamespace(respond=lambda *args: forwarded.append(args))
        row = {'generation': generation}
        # Use the actual managed frame consumer with a synthetic callback. Do not launch a worker.
        assert _prompt_frame(authority, ref, row, worker, {'type': 'approval', 'data': {
            'request_id': 'managed-id', 'command': 'Synthetic preview', 'description': 'Managed request'}})
        assert 'managed-id' in live.controls.remote_responders
        assert [item['request_id'] for item in gate.list_gateway_approvals(route)] == [native]
        # The monitor cannot use an actor without session:read or a different profile.
        unauthorized = AuthorityConnection(authority, object(), {'user_id': 'synthetic', 'capabilities': []})
        try:
            denied = await unauthorized.dispatch({'id': 1, 'method': 'approval.actionable', 'params': {'session_id': sid}})
            assert denied['error']['data']['reason'] == 'permission_denied'
        finally:
            await unauthorized.close()
        expected = [
            {'request_id': native, 'command': '', 'description': 'Review the synthetic item',
             'choices': ['once', 'deny'], 'allow_permanent': False},
            {'request_id': 'managed-id', 'command': 'Synthetic preview', 'description': 'Managed request',
             'choices': ['once', 'deny', 'session', 'always'], 'allow_permanent': True},
        ]
        async with _socket(app, _ticket(authority)) as rpc:
            wrong = await rpc('approval.actionable', session_id=sid, profile='foreign')
            assert wrong['error']['data']['reason'] == 'invalid_params'
            for extra in ({'request_id': native}, {'choice': 'once'}, {'execution_generation': generation}):
                invalid = await rpc('approval.actionable', session_id=sid, **extra)
                assert invalid['error']['data']['reason'] == 'invalid_params'
            absent = await rpc('approval.actionable', session_id='unattached-fixture')
            assert absent['error']['data']['reason'] == 'not_found'
            assert 'unattached-fixture' not in authority.sessions
            cursor = live.event_stream.watermark()
            assert (await rpc('approval.pending', session_id=sid))['result'] == {'approvals': expected}
            for _ in range(2):
                assert (await rpc('approval.actionable', session_id=sid))['result'] == {'approvals': expected}
            assert (await rpc('approval.received', session_id=sid, request_id=native))['result'] == {'acknowledged': True}
            assert (await rpc('approval.received', session_id=sid, request_id='managed-id'))['result'] == {'acknowledged': False}
            for key in (native, 'managed-id'):
                # Simulate an earlier generation still in the projection. A read must never prune it.
                prompt = live.controls.pending[key][1]
                with monkeypatch.context() as stale:
                    stale.setitem(prompt, 'execution_generation', generation - 1)
                    seen = (await rpc('approval.actionable', session_id=sid))['result']['approvals']
                    assert seen == [item for item in expected if item['request_id'] != key]
                assert live.controls.pending[key][1] is prompt
            assert not live.subscribers and live.event_stream.watermark() == cursor
            assert not waiters[0].done() and not forwarded
            assert _prompt_frame(authority, ref, row, worker, {'type': 'prompt_settled', 'prompt_id': 'managed-id'})
            assert await _pending(rpc, sid) == [native]
            gate.unregister_gateway_notify(route)
            assert (await asyncio.wait_for(waiters[0], 5))['choice'] is None
            cursor = live.event_stream.watermark()
            assert await _pending(rpc, sid) == []
            assert native in live.controls.pending and live.event_stream.watermark() == cursor
        release.set()
        await asyncio.wait_for(asyncio.shield(pump), 5)
        assert not forwarded and turns == ['Read-only check']
    finally:
        if route is not None:
            gate.unregister_gateway_notify(route)
        release.set()
        if waiters:
            await asyncio.wait_for(asyncio.gather(*waiters, return_exceptions=True), 5)
        if pump is not None and not pump.done():
            await asyncio.wait_for(asyncio.shield(pump), 5)
        close_stores_under(tmp_path)


@pytest.mark.asyncio
async def test_idle_orphan_then_an_exact_managed_request_preserve_the_owner_wire(tmp_path):
    """Verify the older Desktop wire with a live generation and a real managed prompt registration."""
    from types import SimpleNamespace
    from gateway.session_authority import LiveSession, SessionAuthority
    from gateway.session_contract import SessionRef
    from gateway.session_controls import AuthorityConnection
    from gateway.session_managed_worker import _prompt_frame
    from tests.fixtures.storage_seed import seed_session
    from tests.gateway.fixtures.storage_handles import storage_handle

    with storage_handle(tmp_path) as db:
        seed_session(db, 's', 'test')
        epoch = db.runtime.begin_epoch(instance_id='current')
        authority = SessionAuthority(SimpleNamespace(_draining=False), profile_id='owned',
                                     instance_id='current', persistence=db, epoch=epoch)
        live = authority.sessions['s'] = LiveSession(None, 'route')
        live.controls.pending['old'] = ('route', {
            'kind': 'approval', 'prompt_id': 'old', 'execution_generation': 1,
            'command': '', 'description': 'Withdrawn', 'choices': ['once', 'deny']})
        viewer = AuthorityConnection(authority, object(), {'user_id': 'owner', 'capabilities': ['session:read']})

        async def read():
            return (await viewer.dispatch({'id': 1, 'method': 'approval.actionable', 'params': {'session_id': 's'}}))['result']

        def respond(*args):
            pytest.fail('A monitor read must not answer an approval')

        try:
            assert await read() == {'approvals': []}
            legacy = await viewer.dispatch({'id': 3, 'method': 'approval.pending', 'params': {'session_id': 's'}})
            assert [item['request_id'] for item in legacy['result']['approvals']] == ['old']
            db.admissions.admit(epoch=epoch, principal_id='owner', session_id='s',
                                request_id='synthetic', payload={'text': 'Sample'})
            claim = db.admissions.claim(epoch=epoch, session_id='s')
            assert claim.generation == 1
            row = {'generation': claim.generation}
            sid = SessionRef('owned', 's')
            assert _prompt_frame(authority, sid, row, SimpleNamespace(respond=respond),
                                 {'type': 'approval', 'data': {'request_id': 'p1', 'command': 'Sample',
                                 'description': 'Review', 'allow_session': False, 'allow_permanent': True}})
            live.controls.pending['c1'] = (object(), {'kind': 'clarify', 'prompt_id': 'c1',
                                                      'execution_generation': 1, 'question': 'Which?'})
            assert await read() == {'approvals': [{'request_id': 'p1', 'command': 'Sample', 'description': 'Review',
                                                   'choices': ['once', 'deny', 'always'], 'allow_permanent': True}]}
            received = await viewer.dispatch({'id': 2, 'method': 'approval.received',
                                              'params': {'session_id': 's', 'request_id': 'p1'}})
            assert received['result'] == {'acknowledged': False}
            live.controls.remote_responders['p1'] = None
            assert await read() == {'approvals': []}
            del live.controls.remote_responders['p1']
            assert await read() == {'approvals': []}
            assert set(live.controls.pending) == {'old', 'p1', 'c1'} and not live.subscribers
        finally:
            await viewer.close()
