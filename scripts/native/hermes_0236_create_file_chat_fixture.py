"""Exercise exact owner Webapp file-chat creation and HTTP discovery in an isolated 0.23.6 candidate."""
import json
from pathlib import Path
import re
from types import SimpleNamespace
from uuid import uuid4

import pytest

from gateway.config import PlatformConfig
from gateway.session_contract import SessionRef
from gateway.session_controls import AuthorityConnection
from gateway.platforms.api_server import APIServerAdapter
from persistence_assembly import close_stores_under
from tests.gateway.test_session_stored_reads import _call
from hermes_0236_private_files_fixture import _item, _part


async def _setup(tmp_path, monkeypatch):
    from gateway.config import GatewayConfig
    from gateway.run import GatewayRunner
    from gateway.session_authority import SessionAuthority, initialize_session_authority
    from persistence_assembly import open_persistence, profile_scope

    monkeypatch.setenv('HERMES_HOME', str(tmp_path))
    monkeypatch.setattr('gateway.session_worker_reservation.owner_worker_subject', lambda: 'uid:8001')
    # Do not probe tools, Git or the network for unrelated inventory.
    monkeypatch.setattr('gateway.session_local_inventory.session_inventory', lambda *_: {})
    monkeypatch.setattr(SessionAuthority, '_schedule', lambda self, ref: None)
    runner = GatewayRunner(GatewayConfig(sessions_dir=tmp_path / 'sessions'))
    store = open_persistence(profile_scope(home=tmp_path))
    monkeypatch.setattr(GatewayRunner, 'persistence', store)
    authority = await initialize_session_authority(runner, profile_id=str(tmp_path),
                                                    instance_id='isolated', persistence=store)
    return runner, authority


def _phone(authority, **changes):
    # The login is already authenticated here. Use host scope without a native ticket or instance claim.
    identity = dict(provider='basic', user_id='owner-fixture', profile_id=authority.profile_id,
                    profile_scope='host')
    identity.update(changes)
    return AuthorityConnection(authority, SimpleNamespace(write=lambda _: None), identity,
                               operator=True)


async def _page(authority):
    # Use the actual bearer gate, query parser and response projection with the same isolated store.
    key = uuid4().hex
    adapter = APIServerAdapter(PlatformConfig(enabled=True, extra={'key': key}))
    adapter._session_db = authority.persistence
    request = SimpleNamespace(method='GET', path_qs='/api/sessions?limit=50&offset=0',
                              query={'limit': '50', 'offset': '0'}, headers={})
    denied = await adapter._handle_list_sessions(request)
    assert denied.status == 401
    request.headers = {'Authorization': 'Bearer ' + key}
    response = await adapter._handle_list_sessions(request)
    assert response.status == 200
    return json.loads(response.body)['data']


async def _describe(owner):
    desc = (await _call(owner, 'runtime.describe'))['result']
    auth = owner.authority
    assert (desc['profile_id'], desc['instance_id'], desc['authority_epoch']) == (
        auth.profile_id, auth.instance_id, auth.epoch)
    assert type(auth.epoch) is int and auth.epoch >= 0
    assert {'local-cli-create-v1', 'durable-admission-v1', 'event-replay-v1',
            'session-transcript-v1', 'session-private-files-v1'} <= set(desc['capabilities'])
    assert 'gui' in desc['session_create']['sources']
    assert {'request_id', 'source'} <= set(desc['session_create']['parameters'])
    assert desc.get('skin') is None or isinstance(desc['skin'], dict)
    return (desc['profile_id'], desc['instance_id'], desc['authority_epoch'])


async def _read_gate(owner):
    response = await _call(owner, 'session.list', scope='live', limit=1)
    assert response['result']['scope'] == 'live'
    assert isinstance(response['result']['sessions'], list)
    return len(response['result']['sessions'])


def _empty_snapshot(view, auth):
    sid = view['session_id']
    assert re.fullmatch(r'local-[0-9a-f]{64}', sid) and view['stored_session_id'] == sid
    assert view['authority_epoch'] == auth.epoch
    assert view['info']['profile_id'] == auth.profile_id
    assert view['info']['desktop_protocol'] == 'hermes-gateway-v1'
    assert view['info']['source'] == 'gui'
    for key in ('subscription_id', 'replay_epoch'):
        assert isinstance(view[key], str) and 0 < len(view[key]) <= 256
    for key in ('last_sequence', 'revision', 'execution_generation', 'message_count'):
        assert type(view[key]) is int and view[key] >= 0
    assert view['message_count'] == 0
    assert view['messages'] == view['pending'] == view['prompts'] == []
    assert view.get('open_requests', []) == []
    assert view['running'] is False and view.get('queue_held', False) is False
    return sid


@pytest.mark.asyncio
async def test_reviewed_gui_create_appears_on_first_api_page_and_reopens_for_files(tmp_path, monkeypatch):
    runner, auth = await _setup(tmp_path, monkeypatch)
    turns = []

    async def receive(event):
        turns.append((event.text, event.media_types, [Path(name).read_bytes() for name in event.media_urls]))
        return 'ok'

    runner._handle_message = receive
    owner = _phone(auth)
    try:
        assert owner.actor.subject == 'uid:8001' and not owner.native_owner
        desc = await _describe(owner)
        assert await _read_gate(owner) == 0
        await owner.close()
        owner = _phone(auth)
        assert await _describe(owner) == desc
        assert await _read_gate(owner) == 0
        # No title, routing override, prompt, upload or other launch parameter.
        create = await _call(owner, 'session.create', request_id=str(uuid4()), source='gui')
        assert 'result' in create
        sid = _empty_snapshot(create['result'], auth)
        await owner.close()
        owner = _phone(auth)
        assert await _read_gate(owner) == 1
        row, = await _page(auth)
        assert (row['id'], row['source'], row['message_count']) == (sid, 'gui', 0)
        # A live canonical session can be absent from the stored legacy picker.
        assert await _describe(owner) == desc
        stored = await _call(owner, 'session.list', scope='stored', limit=200)
        assert not stored['result']['sessions'] and stored['result']['next_cursor'] is None
        await owner.close()
        owner = _phone(auth)
        assert await _describe(owner) == desc
        live = await _call(owner, 'session.list', scope='live', limit=200)
        row, = live['result']['sessions']
        assert (row['id'], row['session_id'], row['source'], row['message_count']) == (sid, sid, 'gui', 0)
        # The live-view confirmation opens a new channel and checks the reviewed row again.
        await owner.close()
        owner = _phone(auth)
        assert await _describe(owner) == desc
        checked = await _call(owner, 'session.list', scope='live', limit=200)
        assert checked['result']['sessions'] == [row]
        data = b'reviewed synthetic file'
        meta = _item(0, 'note.txt', 'text/plain', data)
        blocked = await _part(owner, sid, meta, data)
        assert blocked['error']['data']['reason'] == 'permission_denied'  # no subscription
        resumed = await _call(owner, 'session.resume', session_id=sid, omit_messages=True)
        assert resumed['result']['messages_omitted'] is True
        assert _empty_snapshot(resumed['result'], auth) == sid
        assert not auth.persistence.admissions.list(session_id=sid, pending_only=False)
        assert not turns
        # This is a separate explicit first attachment send. No upload is part of creation.
        upload = await _part(owner, sid, meta, data)
        assert upload['result']['verified'] == meta['sha256']
        assert not auth.persistence.admissions.list(session_id=sid, pending_only=False)
        sent = await _call(owner, 'prompt.files.submit', session_id=sid, submission_id=str(uuid4()),
                           files=[meta], text='')
        assert 'result' in sent
        await auth._drain(SessionRef(auth.profile_id, sid))
        assert turns == [('', ['text/plain'], [data])]
        receipt = await _call(owner, 'prompt.receipt', session_id=sid, admission_id=sent['result']['admission_id'])
        assert receipt['result']['status'] == 'terminal'
    finally:
        await owner.close()
        close_stores_under(tmp_path)


@pytest.mark.asyncio
async def test_create_descriptor_does_not_replace_actor_grants_or_profile(tmp_path, monkeypatch):
    _, auth = await _setup(tmp_path, monkeypatch)
    try:
        for changes, reason in (
                ({'capabilities': ['session:read']}, 'permission_denied'),
                ({'profile_id': 'different'}, 'profile_mismatch'),
                ({'instance_id': 'different'}, 'permission_denied')):
            owner = _phone(auth, **changes)
            try:
                if 'instance_id' in changes:
                    gate = await _call(owner, 'session.list', scope='live', limit=1)
                    assert gate['error']['data']['reason'] == 'permission_denied'
                else:
                    # Neither a descriptor nor a successful empty read proves create permission.
                    await _describe(owner)
                    assert await _read_gate(owner) == 0
                result = await _call(owner, 'session.create', request_id=str(uuid4()), source='gui')
                assert result['error']['data']['reason'] == reason
                assert not await _page(auth)
            finally:
                await owner.close()
    finally:
        close_stores_under(tmp_path)


@pytest.mark.asyncio
async def test_failed_open_can_still_have_committed_the_chat(tmp_path, monkeypatch):
    _, auth = await _setup(tmp_path, monkeypatch)
    owner = _phone(auth, capabilities=['session:create'])
    try:
        await _describe(owner)
        gate = await _call(owner, 'session.list', scope='live', limit=1)
        assert gate['error']['data']['reason'] == 'permission_denied'
        # Only this isolated negative control proceeds after a denied preflight.
        result = await _call(owner, 'session.create', request_id=str(uuid4()), source='gui')
        # 0.23.6 commits before attempting the initial viewer attach. A refusal can be post-commit.
        assert result['error']['data']['reason'] == 'permission_denied'
        await owner.close()
        owner = _phone(auth)
        row, = await _page(auth)
        assert row['source'] == 'gui' and row['message_count'] == 0
        assert re.fullmatch(r'local-[0-9a-f]{64}', row['id'])
        assert not auth.persistence.admissions.list(session_id=row['id'], pending_only=False)
    finally:
        await owner.close()
        close_stores_under(tmp_path)
