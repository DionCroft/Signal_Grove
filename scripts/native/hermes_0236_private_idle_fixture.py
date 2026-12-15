"""Isolated Signal Grove inbox checks using real one-use tickets and in-memory ASGI frames.

Run only against the disposable Hermes 0.23.6 watch overlay. No listener, device,
external producer, sign-in, inference, background workers or real sessions.
"""
import asyncio
from contextlib import asynccontextmanager
import json
import re

import pytest

from gateway.session_private_producers import admit_owner_message
from persistence.core.errors import AuthorityRefusal
from persistence_assembly import close_stores_under
from tests.gateway.test_session_end_delegations import _record_turns


async def _private_dm(tmp_path, monkeypatch):
    """A fresh owner and empty chat. The normal authority schedules its own queue."""
    from gateway.config import GatewayConfig
    from gateway.run import GatewayRunner
    from gateway.session_authority import initialize_session_authority
    from gateway.session_contract import SessionActor
    from gateway.session_local import create_local_session
    from persistence_assembly import open_persistence, profile_scope

    monkeypatch.setenv('HERMES_HOME', str(tmp_path))
    # Give the local owner a synthetic OS subject on both Windows and Linux.
    monkeypatch.setattr('gateway.session_worker_reservation.owner_worker_subject', lambda: 'uid:44333')
    runner = GatewayRunner(GatewayConfig(sessions_dir=tmp_path / 'sessions'))
    turns = _record_turns(runner)
    persistence = open_persistence(profile_scope(home=tmp_path))
    monkeypatch.setattr(GatewayRunner, 'persistence', persistence)
    authority = await initialize_session_authority(
        runner, profile_id=str(tmp_path), instance_id='idle-fixture', persistence=persistence)
    actor = SessionActor('uid:44333', authority.profile_id,
                         frozenset({'session:create', 'session:read', 'session:submit'}), 'trusted-host')
    ref = create_local_session(authority, actor, dict(
        request_id='empty-chat', source='cli', model='fixture', toolsets=[]))
    return authority, actor, ref, turns


def _isolated_webapp(authority, monkeypatch):
    from hermes_cli import web_server
    from tui_gateway import ws

    monkeypatch.setattr(web_server, '_DASHBOARD_EMBEDDED_CHAT_ENABLED', True)
    for name, value in {'auth_required': True, 'bound_host': '127.0.0.1',
                        'ui_surface': 'webapp', 'session_authority': authority}.items():
        monkeypatch.setattr(web_server.app.state, name, value, raising=False)
    # No plugin discovery, background file watchers or process heartbeat in the fixture.
    monkeypatch.setattr('hermes_cli.mcp_startup.start_deferred_mcp_discovery_now', lambda: None)
    monkeypatch.setattr(ws, '_start_backend_liveness', lambda: None)
    monkeypatch.setattr(ws.server, '_ensure_skin_watcher', lambda: None)
    monkeypatch.setattr(ws.server, '_ensure_lease_watcher', lambda: None)
    return web_server.app


def _ticket(authority, *, socket='gateway', home=None):
    from hermes_cli.web_routers.webapp import mint_socket_ticket
    return mint_socket_ticket({'user_id': 'synthetic-owner', 'provider': 'basic'}, socket,
                              profile_home=home or authority.profile_id)


@asynccontextmanager
async def _socket(app, ticket, *, refused=None):
    from fastapi import WebSocket
    from hermes_cli.web_routers.chat_ws import gateway_ws

    incoming, outgoing = asyncio.Queue(16), asyncio.Queue(16)
    protocols = ['hermes-gateway-v1', 'hermes-gateway-ticket.' + ticket]
    scope = dict(type='websocket', path='/api/ws', app=app, scheme='wss', query_string=b'',
                 client=('127.0.0.1', 12345), server=('127.0.0.1', 443), subprotocols=protocols,
                 headers=[(b'host', b'127.0.0.1'),
                          (b'sec-websocket-protocol', ', '.join(protocols).encode('ascii'))])
    await incoming.put({'type': 'websocket.connect'})
    task = asyncio.create_task(gateway_ws(WebSocket(scope, incoming.get, outgoing.put)))

    async def frame():
        event = await asyncio.wait_for(outgoing.get(), 5)
        assert event['type'] == 'websocket.send'
        return json.loads(event['text'])

    serial = 0

    async def rpc(method, **params):
        nonlocal serial
        serial += 1
        request = {'id': serial, 'jsonrpc': '2.0', 'method': method, 'params': params}
        await incoming.put({'type': 'websocket.receive', 'text': json.dumps(request)})
        for _ in range(8):
            result = await frame()
            if result.get('method') == 'event':
                continue
            assert result['id'] == serial
            return result
        pytest.fail('Expected bounded response to the outstanding request')

    try:
        first = await asyncio.wait_for(outgoing.get(), 5)
        if refused is not None:
            assert first['type'] == 'websocket.close' and first['code'] == refused
            yield None
            return
        assert first['type'] == 'websocket.accept' and first['subprotocol'] == 'hermes-gateway-v1'
        ready = (await frame())['params']
        assert ready['type'] == 'gateway.ready' and ready['payload']['session_authority'] is True
        yield rpc
    finally:
        if not task.done():
            await incoming.put({'type': 'websocket.disconnect', 'code': 1000})
        await asyncio.wait_for(task, 5)


async def _poll(rpc, authority, ref, cursor=None):
    descriptor = (await rpc('runtime.describe'))['result']
    assert descriptor['profile_id'] == authority.profile_id
    assert descriptor['instance_id'] == authority.instance_id
    assert descriptor['authority_epoch'] == authority.epoch
    assert {'durable-admission-v1', 'event-replay-v1', 'session-transcript-v1',
            'session-delivery-identity-v1', 'session-private-notes-v1'} <= set(descriptor['capabilities'])
    # Match the oldest-first page used by CanonicalGatewayChannel.readScheduledDeliveries.
    query = dict(session_id=ref.session_id, order='oldest', limit=20, inline_images=False,
                 include_delivery_identity=True, include_private_notes=True)
    if cursor is not None:
        query['cursor'] = cursor
    page = (await rpc('session.transcript', **query))['result']
    assert page['session_id'] == ref.session_id and 0 < len(page['next_cursor']) <= 1024
    assert not authority.sessions[ref.session_id].subscribers
    return page


@pytest.mark.asyncio
async def test_idle_owner_gets_one_private_note_without_sending_or_attaching(tmp_path, monkeypatch):
    try:
        authority, actor, ref, turns = await _private_dm(tmp_path, monkeypatch)
        app = _isolated_webapp(authority, monkeypatch)
        from hermes_cli.dashboard_auth.ws_tickets import mint_ticket
        first = mint_ticket(user_id='synthetic-owner', provider='basic')
        async with _socket(app, first) as rpc:
            empty = await _poll(rpc, authority, ref)
            assert not empty['rows'] and not empty['delivery_reads']
        async with _socket(app, first, refused=4401):
            pass
        async with _socket(app, _ticket(authority, socket='host-terminal'), refused=4401):
            pass
        async with _socket(app, _ticket(authority, home=str(tmp_path / 'absent')), refused=4403):
            pass

        # A second empty page at the same cursor is the app's eligibility check for alerts.
        async with _socket(app, _ticket(authority)) as rpc:
            idle = await _poll(rpc, authority, ref, empty['next_cursor'])
            assert not idle['reset'] and not idle['rows'] and idle['next_cursor'] == empty['next_cursor']

        event = dict(author='kat', kind='question', source_id='private-fixture-01',
                     text='What next? https://example.invalid/owner')
        assert not authority.sessions[ref.session_id].subscribers
        assert await admit_owner_message(authority, actor, ref, **event) == 'queued'
        scheduled = authority.sessions[ref.session_id].task
        assert scheduled is not None
        await asyncio.wait_for(asyncio.shield(scheduled), 5)
        assert await admit_owner_message(authority, actor, ref, existing_only=True, **event) == 'existing'
        with pytest.raises(AuthorityRefusal, match='admission_conflict'):
            await admit_owner_message(authority, actor, ref, **{**event, 'text': 'replacement'})
        async with _socket(app, _ticket(authority)) as rpc:
            received = await _poll(rpc, authority, ref, empty['next_cursor'])
            note, = received['rows']
            assert note['text'] == 'Question from Kat\n' + event['text']
            assert not received['reset'] and received['next_cursor'] != empty['next_cursor']
            assert note['role'] == 'user' and note['display_kind'] == 'internal_notification'
            assert note['row_kind'] == 'message' and type(note['row_id']) is int and note['row_id'] > 0
            assert not {'media', 'playable_media', 'scheduled_images', 'scheduled_documents'}.intersection(note)
            assert set(note['delivery']) == {'kind', 'id'} and note['delivery']['kind'] == 'private'
            assert re.fullmatch('[0-9a-f]{64}', note['delivery']['id'])
            assert event['source_id'] not in json.dumps(received)
            assert 'completion_admission' not in json.dumps(received)
            assert not received['delivery_reads']
        async with _socket(app, _ticket(authority)) as rpc:
            replay = await _poll(rpc, authority, ref, empty['next_cursor'])
            assert replay == received
            quiet = await _poll(rpc, authority, ref, received['next_cursor'])
            assert not quiet['rows'] and quiet['next_cursor'] == received['next_cursor']
            mark = dict(session_id=ref.session_id, row_id=note['row_id'], delivery_id=note['delivery']['id'],
                        instance_id=authority.instance_id, authority_epoch=authority.epoch)
            for invalid in ({'authority_epoch': authority.epoch + 1}, {'row_id': note['row_id'] + 1}):
                rejected = await rpc('session.delivery.read', **{**mark, **invalid})
                assert 'error' in rejected and 'result' not in rejected
            unchanged = await _poll(rpc, authority, ref, received['next_cursor'])
            assert not unchanged['rows'] and not unchanged['delivery_reads']
            response = await rpc('session.delivery.read', **mark)
            assert response['result'] == {**mark, 'read': True}
        async with _socket(app, _ticket(authority)) as rpc:
            read = await _poll(rpc, authority, ref, received['next_cursor'])
            assert not read['rows'] and read['delivery_reads'] == [mark['delivery_id']]
            quiet = await _poll(rpc, authority, ref, read['next_cursor'])
            assert not quiet['rows'] and not quiet['delivery_reads']
        rows = authority.persistence.admissions.list(session_id=ref.session_id, pending_only=False)
        assert len(rows) == 1 and rows[0].outcome == 'completed'
        assert turns == []
    finally:
        close_stores_under(tmp_path)


@pytest.mark.asyncio
async def test_opt_in_completion_reaches_a_later_monitor_scan_without_prompt_replay(tmp_path, monkeypatch):
    from gateway.session_contract import Submission
    from gateway.session_private_watch import resume_private_completion

    release, started = asyncio.Event(), asyncio.Event()
    observer = None
    try:
        authority, actor, ref, turns = await _private_dm(tmp_path, monkeypatch)
        app = _isolated_webapp(authority, monkeypatch)
        recording = authority.runner._handle_message

        async def simulated_handler(event):
            started.set()
            await asyncio.wait_for(release.wait(), 10)
            return await recording(event)

        monkeypatch.setattr(authority.runner, '_handle_message', simulated_handler)
        submission = Submission('host-request-1', ref, {'text': 'synthetic host request'}, 'queue')
        receipt = await authority.submit(actor, submission, _watch_completion=True)
        await asyncio.wait_for(started.wait(), 5)
        async with _socket(app, _ticket(authority)) as rpc:
            before = await _poll(rpc, authority, ref)
            assert not any('delivery' in row for row in before['rows'])
        observer = asyncio.create_task(resume_private_completion(
            authority, actor, ref, input_id=submission.request_id, existing_only=False, wait_seconds=10))

        async def registered():
            key = (ref.session_id, receipt.admission_id)
            while key not in getattr(authority, '_private_completion_watches', {}):
                if observer.done():
                    pytest.fail('Observer exited before the simulated request settled')
                await asyncio.sleep(0.01)

        await asyncio.wait_for(registered(), 5)
        release.set()
        assert await asyncio.wait_for(observer, 5) == 'queued'
        await asyncio.wait_for(asyncio.shield(authority.sessions[ref.session_id].task), 5)
        assert not authority._private_completion_watches
        assert await resume_private_completion(
            authority, actor, ref, input_id=submission.request_id, existing_only=True) == 'existing'
        async with _socket(app, _ticket(authority)) as rpc:
            after = await _poll(rpc, authority, ref, before['next_cursor'])
            notice, = [row for row in after['rows'] if 'delivery' in row]
            assert notice['delivery']['kind'] == 'private'
            assert notice['text'] == 'A watched Hermes request finished. Check the original reply for details.'
            assert not any(key in json.dumps(notice) for key in (
                submission.request_id, receipt.admission_id, 'synthetic host request', 'private_watch_v1'))
        async with _socket(app, _ticket(authority)) as rpc:
            caught_up = await _poll(rpc, authority, ref, after['next_cursor'])
            assert not caught_up['rows'] and caught_up['next_cursor'] == after['next_cursor']
        rows = authority.persistence.admissions.list(session_id=ref.session_id, pending_only=False)
        assert len(rows) == 2 and all(row.outcome == 'completed' for row in rows)
        assert turns == ['synthetic host request']
    finally:
        release.set()
        if observer is not None:
            observer.cancel()
            await asyncio.gather(observer, return_exceptions=True)
        close_stores_under(tmp_path)
