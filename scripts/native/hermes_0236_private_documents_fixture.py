"""Synthetic documents from the trusted scheduler seam. No filesystem references in RPC input."""
import base64
from hashlib import sha256
from io import BytesIO
import zipfile

import pytest

from gateway.session_authority import admission_row
from gateway.session_completion_documents import valid_document
from gateway.session_completion_media import scheduled_delivery_id
from gateway.session_completion_notes import note_if_unviewed
from gateway.session_local import create_local_session
from persistence.conversation.completion_media import MAX_MEDIA_CHUNK
from persistence.core.errors import AuthorityRefusal
from persistence_assembly import close_stores_under
from tests.fixtures.storage_holder import raw_holder
from tests.fixtures.storage_seed import settle_claim
from tests.gateway.test_scheduled_delivery_identity import _connection, _page
from tests.gateway.test_session_completion_media import _claim, _descriptor_id, _error, _params
from tests.gateway.test_session_end_delegations import _local, _record_turns
from tests.gateway.test_session_stored_reads import _call, _append, _compact_carrying_tail, _summary
from tests.gateway.test_unviewed_completion_notes import _target

FLAGS = {'include_delivery_identity': True, 'include_scheduled_documents': True, 'order': 'latest'}
METHOD = 'session.document.read'
PDF = b'%PDF-1.7\n1 0 obj\n<<>>\nendobj\nstartxref\n0\n%%EOF'
REPORT = b'unit,test\n' * 16000
WORD = 'application/vnd.openxmlformats-officedocument.wordprocessingml.document'


def archive(entries):
    buf = BytesIO()
    with zipfile.ZipFile(buf, 'w') as output:
        for path, data in entries:
            output.writestr(path, data)
    return buf.getvalue()


def test_accepted_outputs_and_rejected_untrusted_content():
    doc = [('word/document.xml', b'<document/>'),
           ('[Content_Types].xml', ('<Override ContentType="' + WORD + '.main+xml" />').encode())]
    assert valid_document(WORD, archive(doc))
    assert valid_document('application/zip', archive([('project/output.txt', b'result')]))
    assert valid_document('application/json', b'{"done": true}')
    for mime, data in (
        ('application/pdf', b'%PDF-1.7\nhttps://invalid.example/'),
        ('application/pdf', b'bad PDF'), ('text/html', b'no'), ('application/json', b'not-json'),
        ('text/plain', b'\x00'), ('text/csv', b'\xff'), ('text/plain', b'a' * (1024**2 + 1)),
        ('text/plain', 'path.txt'), ('application/zip', archive([('../outside', b'x')])),
        (WORD, archive(doc + [('word/vbaProject.bin', b'bad')])), (WORD, archive([doc[0]])),
        ('application/zip', b'PK\x03\x04' + b'x' * 64)
    ):
        assert not valid_document(mime, data)


@pytest.mark.asyncio
async def test_owner_document_ranges_follow_exact_note_and_revoke_after_removal(tmp_path, monkeypatch):
    runner, authority, ref, actor = await _local(tmp_path, monkeypatch)
    store, session = authority.persistence, ref.session_id
    target = _target(runner, authority, ref)
    owner = _connection(authority)
    other = _connection(authority, 'different-owner')
    foreign = _connection(authority, profile_id='different-profile')
    reconnect = None
    turns = _record_turns(runner)
    try:
        capabilities = (await _call(owner, 'runtime.describe'))['result']['capabilities']
        assert 'session-scheduled-documents-v1' in capabilities
        _append(store, target, 'user', 'original')
        _append(store, target, 'assistant', 'answer')
        claim = await _claim(authority, ref, 'Two generated reports')
        delivery = scheduled_delivery_id((ref.profile_id, session), claim.admission_id)
        key = _descriptor_id(delivery, 'text/csv', REPORT)
        params = _params(session, delivery, key)
        content = {'application/pdf': PDF, 'text/csv': REPORT}
        await note_if_unviewed(authority, ref, admission_row(claim), completion_clips=tuple(content.items()))
        _error(await _call(owner, METHOD, **params), 'not_found')
        assert not any('scheduled_documents' in row for row in (await _page(owner, session, **FLAGS))['rows'])
        assert settle_claim(store, claim).outcome == 'completed'
        for kwargs in ({}, {'include_delivery_identity': True, 'include_playable_media': True,
                             'include_scheduled_images': True, 'order': 'latest'}):
            page = await _page(owner, session, **kwargs)
            assert not any('scheduled_documents' in row for row in page['rows'])
        _error(await _call(owner, 'session.transcript', session_id=session, include_scheduled_documents=True),
               'invalid_params')
        for change in ({'order': 'oldest'}, {'include_scheduled_documents': 1}, {'subagent_id': 'other'}):
            _error(await _call(owner, 'session.transcript', session_id=session, **{**FLAGS, **change}),
                   'invalid_params')
        rows = (await _page(owner, session, **FLAGS))['rows']
        [note] = [row for row in rows if 'scheduled_documents' in row]
        assert note['delivery'] == {'kind': 'scheduled', 'id': delivery}
        assert len(note['scheduled_documents']) == 2
        for item in note['scheduled_documents']:
            mime = item['mime_type']
            blob = content[mime]
            assert item == {'kind': 'document', 'id': _descriptor_id(delivery, mime, blob),
                            'size_bytes': len(blob), 'sha256': sha256(blob).hexdigest(), 'mime_type': mime}
        for connection, request, reason in (
            (other, params, 'permission_denied'), (foreign, params, 'profile_mismatch'),
            (owner, {**params, 'offset': True}, 'invalid_params'),
            (owner, {**params, 'path': 'x.pdf'}, 'invalid_params'),
            (owner, {**params, 'limit': MAX_MEDIA_CHUNK + 1}, 'invalid_params'),
            (owner, {**params, 'offset': len(REPORT)}, 'invalid_params'),
            (owner, {**params, 'delivery_id': 'd' * 64}, 'not_found'),
            (owner, {**params, 'attachment_id': 'b' * 64}, 'not_found')
        ):
            _error(await _call(connection, METHOD, **request), reason)
        for method in ('session.media.read', 'session.image.read'):
            _error(await _call(owner, method, **params), 'not_found')
        other_ref = create_local_session(authority, actor, {
            'request_id': 'unrelated-chat', 'source': 'cli', 'model': 'fixture', 'toolsets': []
        })
        _error(await _call(owner, METHOD, **{**params, 'session_id': other_ref.session_id}), 'not_found')
        holder = raw_holder(store)
        holder._execute_write(lambda conn: conn.execute(
            'UPDATE completion_note_documents SET body=zeroblob(size_bytes) WHERE attachment_id=?', (key,)))
        _error(await _call(owner, METHOD, **params), 'not_found')
        holder._execute_write(lambda conn: conn.execute(
            'UPDATE completion_note_documents SET body=? WHERE attachment_id=?', (REPORT, key)))
        first = (await _call(owner, METHOD, **params))['result']
        assert not first['done'] and first['next_offset'] == MAX_MEDIA_CHUNK
        await owner.close()
        reconnect = _connection(authority)
        _compact_carrying_tail(store, target, _summary('## Results\nsynthetic', 2), tail_rows=1)
        visible = (await _page(reconnect, session, **FLAGS))['rows']
        [again] = [row for row in visible if 'scheduled_documents' in row]
        assert again['scheduled_documents'] == note['scheduled_documents']
        second = (await _call(reconnect, METHOD, **{**params, 'offset': first['next_offset']}))['result']
        assert second['done'] and second['total_bytes'] == second['next_offset'] == len(REPORT)
        assert b''.join(base64.b64decode(part['content_base64'], validate=True) for part in (first, second)) == REPORT
        store.messages.clear_transcript(_target(runner, authority, ref))
        _error(await _call(reconnect, METHOD, **params), 'not_found')
        assert turns == []
    finally:
        for conn in (owner, other, foreign, reconnect):
            if conn is not None:
                await conn.close()
        close_stores_under(tmp_path)


@pytest.mark.asyncio
async def test_bad_producer_and_failed_admission_never_expose_a_file(tmp_path, monkeypatch):
    runner, authority, ref, _actor = await _local(tmp_path, monkeypatch)
    owner = _connection(authority)
    store, session = authority.persistence, ref.session_id
    try:
        _append(store, _target(runner, authority, ref), 'user', 'original')
        claim = await _claim(authority, ref, 'Failed document')
        row = admission_row(claim)
        clips = (('application/pdf', PDF),)
        with pytest.raises(AuthorityRefusal, match='invalid_params'):
            await note_if_unviewed(authority, ref, row, completion_clips=(('application/pdf', b'bad'),))
        with pytest.raises(AuthorityRefusal, match='stale_generation'):
            await note_if_unviewed(authority, ref, {**row, 'generation': claim.generation + 1}, completion_clips=clips)
        assert raw_holder(store)._read_one('SELECT count(*) FROM completion_note_documents')[0] == 0
        await note_if_unviewed(authority, ref, row, completion_clips=clips)
        settle_claim(store, claim, outcome='failed')
        delivery = scheduled_delivery_id((ref.profile_id, session), claim.admission_id)
        params = _params(session, delivery, _descriptor_id(delivery, 'application/pdf', PDF))
        _error(await _call(owner, METHOD, **params), 'not_found')
        assert not any('scheduled_documents' in row for row in (await _page(owner, session, **FLAGS))['rows'])
    finally:
        await owner.close()
        close_stores_under(tmp_path)
