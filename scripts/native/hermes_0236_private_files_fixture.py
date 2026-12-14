"""Hermes 0.23.6 native owner fixture. No model, external network or user profile."""
import asyncio
import base64
import hashlib
from pathlib import Path
from types import SimpleNamespace
from uuid import uuid4

import pytest

from gateway.session_controls import AuthorityConnection
from gateway.session_private_files import CHUNK, _uploads
from persistence_assembly import close_stores_under
from tests.gateway.test_session_end_delegations import _local
from tests.gateway.test_session_stored_reads import _call
from tests.gateway.test_session_images import PNG


def _connection(authority, ref, *, allowed=True):
    permissions = ['session:read'] + (['session:submit'] if allowed else [])
    conn = AuthorityConnection(authority, SimpleNamespace(write=lambda _: None), {
        'provider': 'local', 'user_id': 'test-owner', 'profile_id': authority.profile_id,
        'instance_id': authority.instance_id, 'capabilities': permissions})
    conn.subscriptions[ref.session_id] = 'phone'
    authority.sessions[ref.session_id].subscribers['phone'] = conn.actor
    return conn


def _item(index, name, mime, data):
    digest = hashlib.sha256(data).hexdigest()
    ident = hashlib.sha256('\0'.join((str(index), name, mime, digest)).encode()).hexdigest()
    return dict(file_id=ident, index=index, name=name, mime=mime, sha256=digest, size=len(data))


async def _part(conn, session, meta, body, start=0):
    encoded = base64.b64encode(body[start:start + CHUNK]).decode()
    return await _call(conn, 'prompt.files.write', session_id=session, file=meta, data=encoded, offset=start)


@pytest.mark.asyncio
async def test_mixed_media_original_session_reconnect_single_admission(tmp_path, monkeypatch):
    runner, authority, ref, _ = await _local(tmp_path, monkeypatch)
    seen = []

    async def receive(event):
        seen.append((event.text, event.media_types, [Path(name).read_bytes() for name in event.media_urls]))
        return 'ok'
    runner._handle_message = receive
    owner = _connection(authority, ref)
    session = ref.session_id
    files = [(PNG, 'flower.png', 'image/png'), (b'a' * (CHUNK + 9), 'report.md', 'text/markdown'),
             (b'%PDF-1.7\n%%EOF', 'report.pdf', 'application/pdf')]
    metadata = [_item(i, name, mime, data) for i, (data, name, mime) in enumerate(files)]
    request = dict(session_id=session, files=metadata, text='', submission_id=str(uuid4()))
    try:
        assert 'session-private-files-v1' in (await _call(owner, 'runtime.describe'))['result']['capabilities']
        for i, (body, name, mime) in enumerate(files):
            first = await _part(owner, session, metadata[i], body)
            assert first['result']['next'] == min(len(body), CHUNK)
            if len(body) > CHUNK:
                assert first['result']['verified'] is None
                early = await _call(owner, 'prompt.files.submit', **request)
                assert 'error' in early
                await owner.close()
                owner = _connection(authority, ref)
                again = await _part(owner, session, metadata[i], body)
                assert again['result'] == first['result']
                first = await _part(owner, session, metadata[i], body, CHUNK)
            assert first['result']['verified'] == metadata[i]['sha256']
        assert not seen
        saved = await _call(owner, 'prompt.files.submit', **request)
        assert 'result' in saved, saved
        assert not _uploads
        duplicate = await _call(owner, 'prompt.files.submit', **request)
        assert 'error' in duplicate
        await authority._drain(ref)
        assert len(seen) == 1
        assert seen[0][0] == ''
        assert seen[0][1] == [item[2] for item in files]
        assert seen[0][2] == [item[0] for item in files]
        receipt = await _call(owner, 'prompt.receipt', session_id=session,
                              admission_id=saved['result']['admission_id'])
        assert receipt['result']['status'] == 'terminal'
    finally:
        await owner.close()
        close_stores_under(tmp_path)


@pytest.mark.asyncio
async def test_refuse_unsafe_files_changed_bytes_and_read_only_source(tmp_path, monkeypatch):
    _, authority, ref, _ = await _local(tmp_path, monkeypatch)
    owner = _connection(authority, ref)
    reader = _connection(authority, ref, allowed=False)
    session = ref.session_id
    meta = _item(0, 'note.txt', 'text/plain', b'ok')
    try:
        for conn, sid, part, body in [
                (reader, session, meta, b'ok'), (owner, 'another', meta, b'ok'),
                (owner, session, meta, b'no'), (owner, session, dict(meta, path='not-allowed'), b'ok'),
                (owner, session, _item(0, '../note.txt', 'text/plain', b'ok'), b'ok'),
                (owner, session, _item(0, 'note.mp4', 'video/mp4', b'no'), b'no'),
                (owner, session, _item(0, 'note.txt', 'application/pdf', b'no'), b'no')]:
            assert 'error' in await _part(conn, sid, part, body)
        assert not _uploads
        assert not authority.persistence.admissions.list(session_id=session, pending_only=False)
    finally:
        await reader.close()
        await owner.close()
        close_stores_under(tmp_path)


@pytest.mark.asyncio
async def test_voice_and_clip_integrity_expiration_and_receipt(tmp_path, monkeypatch):
    from gateway.session_private_files import _expire
    runner, authority, ref, _ = await _local(tmp_path, monkeypatch)
    owner = _connection(authority, ref)
    seen = []
    async def receive(event):
        seen.append((event.text, list(event.media_types), [Path(p).read_bytes() for p in event.media_urls]))
        return 'ok'
    runner._handle_message = receive
    session = ref.session_id
    # Signature-bearing transport fixtures, intentionally not decoder tests.
    files = [(b'\0\0\0\x18ftypM4A ' + b'a' * 99, 'voice.m4a', 'audio/mp4'),
             (b'\0\0\0\x18ftypisom' + b'b' * 99, 'clip.mp4', 'video/mp4')]
    items = [_item(i, name, mime, data) for i, (data, name, mime) in enumerate(files)]
    request = dict(session_id=session, files=items, text='inspect both', submission_id=str(uuid4()))
    try:
        for i, (body, _, _) in enumerate(files):
            assert 'result' in await _part(owner, session, items[i], body)
        assert all(k[-2] == session for k in _uploads)
        for part in _uploads.values():
            part.expires = 0
        _expire()
        assert not _uploads
        assert 'error' in await _call(owner, 'prompt.files.submit', **request)
        assert not seen
        for i, (body, _, _) in enumerate(files):
            assert 'result' in await _part(owner, session, items[i], body)
        assert 'error' in await _call(owner, 'prompt.files.submit', **dict(request, files=items[::-1]))
        result = await _call(owner, 'prompt.files.submit', **request)
        assert 'result' in result, result
        assert not _uploads
        await authority._drain(ref)
        assert seen == [('inspect both', [f[2] for f in files], [f[0] for f in files])]
        await owner.close()
        owner = _connection(authority, ref)
        received = await _call(owner, 'prompt.receipt', session_id=session,
                               admission_id=result['result']['admission_id'])
        assert received['result']['status'] == 'terminal'
        assert len(seen) == 1
    finally:
        await owner.close()
        close_stores_under(tmp_path)
