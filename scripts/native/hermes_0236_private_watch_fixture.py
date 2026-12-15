"""Run inside the isolated Hermes 0.23.6 candidate with delivery-read fixtures."""
import asyncio
from dataclasses import replace
import json

import pytest

from gateway.session_contract import Submission
from gateway.session_private_watch import watch_private_completion
from gateway.session_private_notes import admit_private_note
from persistence.core.errors import AuthorityRefusal
from persistence_assembly import close_stores_under
from tests.gateway.test_scheduled_delivery_identity import _connection, _noted, _page
from tests.gateway.test_session_end_delegations import _local, _record_turns
from tests.gateway.test_session_stored_reads import _call
from hermes_0236_delivery_reads_fixture import _owner, _mark, FLAGS


@pytest.mark.asyncio
async def test_real_settlement_single_note_and_cross_device_catchup(tmp_path, monkeypatch):
    runner, authority, ref, actor = await _local(tmp_path, monkeypatch)
    owner, phone = _owner(authority), _connection(authority)
    turns = _record_turns(runner)
    sid = ref.session_id
    async def watch(**options):
        return await watch_private_completion(authority, actor, ref, admission_id=receipt.admission_id, **options)
    job = None
    try:
        # An ordinary unwatched message must still produce just its normal reply.
        await authority.submit(actor, Submission('ordinary', ref, {'text': 'first'}, 'queue'))
        await authority._drain(ref)
        start = await _page(phone, sid, order='oldest', **FLAGS)
        assert not _noted(start['rows'])
        receipt = await authority.submit(actor, Submission('desktop-synthetic', ref,
                                          {'text': 'SYNTHETIC PRIVATE SOURCE'}, 'queue'))
        with pytest.raises(AuthorityRefusal, match='not_found'):
            await watch(existing_only=True)
        job = asyncio.create_task(watch(wait_seconds=30))
        await asyncio.sleep(0)
        assert (sid, receipt.admission_id) in authority._private_completion_watches
        with pytest.raises(AuthorityRefusal, match='busy'):
            await watch(wait_seconds=0)
        await authority._drain(ref)
        assert await asyncio.wait_for(job, timeout=5) == 'queued'
        assert not authority._private_completion_watches
        # A dropped ACK can be resolved, even while the note awaits the drain.
        assert await watch(existing_only=True) == 'existing'
        assert await watch(wait_seconds=0) == 'existing'
        await authority._drain(ref)
        assert turns == ['first', 'SYNTHETIC PRIVATE SOURCE']
        await phone.close()
        phone = _connection(authority)
        new = await _page(phone, sid, order='oldest', cursor=start['next_cursor'], **FLAGS)
        note, = _noted(new['rows'])
        assert note['delivery']['kind'] == 'private'
        assert note['text'] == 'A watched Hermes request finished. Check the original reply for details.'
        assert all(field not in json.dumps(note) for field in (
            receipt.admission_id, 'desktop-synthetic', 'request-v1', 'SYNTHETIC PRIVATE SOURCE'))
        params = _mark(authority, sid, note)
        assert (await _call(owner, 'session.delivery.read', **params))['result']['read'] is True
        delta = await _page(phone, sid, order='oldest', cursor=new['next_cursor'], **FLAGS)
        assert not delta['rows'] and delta['delivery_reads'] == [params['delivery_id']]
        quiet = await _page(phone, sid, order='oldest', cursor=delta['next_cursor'], **FLAGS)
        assert not quiet['rows'] and not quiet['delivery_reads']
    finally:
        if job is not None:
            job.cancel()
            await asyncio.gather(job, return_exceptions=True)
        await owner.close()
        await phone.close()
        close_stores_under(tmp_path)


@pytest.mark.asyncio
async def test_watch_refuses_other_owner_and_no_synthetic_source_or_recursive_wake(tmp_path, monkeypatch):
    runner, authority, ref, actor = await _local(tmp_path, monkeypatch)
    turns = _record_turns(runner)
    async def watch(sender, target, key, **kwargs):
        return await watch_private_completion(authority, sender, target, admission_id=key, **kwargs)
    try:
        receipt = await authority.submit(actor, Submission('req', ref, {'text': 'content'}, 'queue'))
        key = receipt.admission_id
        await authority._drain(ref)
        for sender, target in (
            (replace(actor, subject='foreign', capabilities=actor.capabilities | {'session:control', 'session:operator'}), ref),
            (replace(actor, profile_id='different'), ref),
            (replace(actor, capabilities=frozenset({'session:submit'})), ref),
            (replace(actor, capabilities=frozenset({'session:read'})), ref),
            (actor, replace(ref, session_id='absent')),
            (actor, replace(ref, profile_id='other')),
        ):
            with pytest.raises(AuthorityRefusal):
                await watch(sender, target, key)
        for invalid in ('', 'unknown', 'a'*32, None, 1, 'a'*33):
            with pytest.raises(AuthorityRefusal):
                await watch(actor, ref, invalid)
        for options in ({'existing_only': 1}, {'wait_seconds': -1}, {'wait_seconds': True}, {'wait_seconds': 3601}):
            with pytest.raises(AuthorityRefusal):
                await watch(actor, ref, key, **options)
        with pytest.raises(AuthorityRefusal, match='not_found'):
            await watch(actor, ref, key, existing_only=True)
        assert len(authority.persistence.admissions.list(session_id=ref.session_id, pending_only=False)) == 1
        assert await admit_private_note(authority, actor, ref, event_id='other', text='not a prompt') == 'queued'
        await authority._drain(ref)
        rows = authority.persistence.admissions.list(session_id=ref.session_id, pending_only=False)
        internal, = [row for row in rows if row.admission_id != key]
        with pytest.raises(AuthorityRefusal):
            await watch(actor, ref, internal.admission_id)
        assert not authority._private_completion_watches
        assert turns == ['content']
    finally:
        close_stores_under(tmp_path)


@pytest.mark.asyncio
async def test_cancel_timeout_unsettled_and_replaced_authority_fail_closed(tmp_path, monkeypatch):
    runner, authority, ref, actor = await _local(tmp_path, monkeypatch)
    turns = _record_turns(runner)
    try:
        receipt = await authority.submit(actor, Submission('req2', ref, {'text': 'content'}, 'queue'))
        async def watch(seconds=30):
            return await watch_private_completion(authority, actor, ref,
                                                  admission_id=receipt.admission_id, wait_seconds=seconds)
        pending = asyncio.create_task(watch())
        await asyncio.sleep(0)
        pending.cancel()
        with pytest.raises(asyncio.CancelledError):
            await pending
        assert not authority._private_completion_watches
        with pytest.raises(AuthorityRefusal, match='not_found'):
            await watch(0)
        current = authority.receipt
        async def altered(*args):
            good = await current(*args)
            return replace(good, status='unknown', outcome=None)
        with monkeypatch.context() as changes:
            changes.setattr(authority, 'receipt', altered)
            with pytest.raises(AuthorityRefusal, match='not_found'):
                await watch(0)
        await authority._drain(ref)
        async def changed_epoch(*args):
            return replace(await current(*args), authority_epoch=authority.epoch + 1)
        with monkeypatch.context() as changes:
            changes.setattr(authority, 'receipt', changed_epoch)
            with pytest.raises(AuthorityRefusal):
                await watch(0)
        with monkeypatch.context() as changes:
            changes.setattr(runner, '_external_drain_active', True, raising=False)
            with pytest.raises(AuthorityRefusal, match='runtime_draining'):
                await watch(0)
        with monkeypatch.context() as changes:
            changes.setattr(authority, 'retired', True, raising=False)
            with pytest.raises(AuthorityRefusal):
                await watch(0)
        assert not authority._private_completion_watches
        assert len(authority.persistence.admissions.list(session_id=ref.session_id, pending_only=False)) == 1
        assert turns == ['content']
    finally:
        close_stores_under(tmp_path)


@pytest.mark.asyncio
@pytest.mark.parametrize('outcome,phrase', [('failed', 'reported a failure'), ('interrupted', 'was interrupted')])
async def test_terminal_notice_contains_no_raw_errors(tmp_path, monkeypatch, outcome, phrase):
    from gateway.session_results import execution_result

    runner, authority, ref, actor = await _local(tmp_path, monkeypatch)
    phone = _connection(authority)
    calls = []
    async def error(event):
        calls.append(event.text)
        execution_result.get()['result'] = {'final_response': 'SYNTHETIC FAILURE',
            'messages': [], 'completed': False, outcome: True, 'error': 'SYNTHETIC ERROR'}
        return 'SYNTHETIC FAILURE'
    runner._handle_message = error
    try:
        receipt = await authority.submit(actor, Submission('req3', ref, {'text': 'SYNTHETIC PROMPT'}, 'queue'))
        await authority._drain(ref)
        assert (await authority.receipt(actor, ref, receipt.admission_id)).outcome == outcome
        assert await watch_private_completion(authority, actor, ref, admission_id=receipt.admission_id) == 'queued'
        await authority._drain(ref)
        note, = _noted((await _page(phone, ref.session_id, order='oldest', **FLAGS))['rows'])
        assert phrase in note['text']
        assert 'SYNTHETIC' not in json.dumps(note)
        assert calls == ['SYNTHETIC PROMPT']
    finally:
        await phone.close()
        close_stores_under(tmp_path)


@pytest.mark.asyncio
async def test_observer_failure_does_not_block_ordinary_delivery(tmp_path, monkeypatch):
    runner, authority, ref, actor = await _local(tmp_path, monkeypatch)
    turns = _record_turns(runner)
    class ClosedObserver:
        def set(self):
            raise RuntimeError('synthetic loop already closed')
    try:
        receipt = await authority.submit(actor, Submission('req4', ref, {'text': 'ordinary'}, 'queue'))
        authority._private_completion_watches = {(ref.session_id, receipt.admission_id): ClosedObserver()}
        await authority._drain(ref)
        assert (await authority.receipt(actor, ref, receipt.admission_id)).outcome == 'completed'
        assert turns == ['ordinary']
        assert len(authority.persistence.admissions.list(session_id=ref.session_id, pending_only=False)) == 1
    finally:
        close_stores_under(tmp_path)


@pytest.mark.asyncio
async def test_immutable_host_only_enrollment_and_legacy_receipts(tmp_path, monkeypatch):
    from gateway.session_private_watch import resume_private_completion

    runner, authority, ref, actor = await _local(tmp_path, monkeypatch)
    turns = _record_turns(runner)
    old = Submission('old', ref, {'text': 'prior'}, 'queue')
    trusted = Submission('trusted', ref, {'text': 'request'}, 'queue')
    try:
        original = await authority.submit(actor, old)
        assert 'private_watch_v1' not in authority.persistence.admissions.get(
            admission_id=original.admission_id).payload
        assert await authority.submit(actor, old) == original
        with pytest.raises(AuthorityRefusal, match='admission_conflict'):
            await authority.submit(actor, old, _watch_completion=True)
        for field in ('private_watch_v1', '_watch_completion'):
            with pytest.raises(AuthorityRefusal, match='invalid_params'):
                await authority.submit(actor, replace(trusted, payload={'text':'request', field: True}))
        receipt = await authority.submit(actor, trusted, _watch_completion=True)
        assert await authority.submit(actor, trusted, _watch_completion=True) == receipt
        from gateway.session_operator import check_local_input, is_viewer_input
        from gateway.session_authority import admission_row
        row = admission_row(authority.persistence.admissions.get(admission_id=receipt.admission_id))
        assert is_viewer_input(row)
        check_local_input(authority, ref, row)
        with pytest.raises(AuthorityRefusal):
            check_local_input(authority, ref, dict(row, request_id='other'))
        with pytest.raises(AuthorityRefusal):
            check_local_input(authority, ref, dict(row, payload={**row['payload'], 'private_watch_v1':'forged'}))
        with pytest.raises(AuthorityRefusal, match='admission_conflict'):
            await authority.submit(actor, trusted)
        with pytest.raises(AuthorityRefusal, match='admission_conflict'):
            await authority.submit(actor, replace(trusted, payload={'text':'changed'}), _watch_completion=True)
        with pytest.raises(AuthorityRefusal):
            await authority.submit(actor, trusted, _watch_completion=1)
        await authority._drain(ref)
        with pytest.raises(AuthorityRefusal, match='permission_denied'):
            await resume_private_completion(authority, actor, ref, input_id='old', existing_only=False)
        assert (await authority.receipt(actor, ref, input_id='old')).admission_id == original.admission_id
        assert turns == ['prior', 'request']
    finally:
        close_stores_under(tmp_path)


async def _fresh_authority(previous, tmp_path, monkeypatch):
    from gateway.session_cron import unbind_owner

    epoch = previous.epoch
    previous.retired = True
    unbind_owner(previous)
    close_stores_under(tmp_path)
    runner, authority, ref, actor = await _local(tmp_path, monkeypatch)
    assert authority is not previous and authority.epoch > epoch
    return runner, authority, ref, actor


@pytest.mark.asyncio
@pytest.mark.parametrize('settle_first', [True, False])
async def test_restart_finds_enrollment_by_input_id_without_replaying_prompt(tmp_path, monkeypatch, settle_first):
    from gateway.session_private_watch import resume_private_completion

    runner, authority, ref, actor = await _local(tmp_path, monkeypatch)
    turns = _record_turns(runner)
    try:
        body = Submission('persisted', ref, {'text': 'one request only'}, 'queue')
        source = await authority.submit(actor, body, _watch_completion=True)
        if settle_first:
            await authority._drain(ref)
        runner, authority, next_ref, actor = await _fresh_authority(authority, tmp_path, monkeypatch)
        assert next_ref == ref
        after = _record_turns(runner)
        with pytest.raises(AuthorityRefusal, match='not_found'):
            await resume_private_completion(authority, actor, ref, input_id='persisted')
        with pytest.raises(AuthorityRefusal):
            await resume_private_completion(authority, actor, ref, input_id='other', existing_only=False)
        with pytest.raises(AuthorityRefusal):
            await resume_private_completion(authority, replace(actor, subject='foreign'), ref,
                                            input_id='persisted', existing_only=False)
        if not settle_first:
            # The old epoch still owns this queued record. Arm the watcher
            # before the new authority claims the original FIFO item.
            armed = asyncio.Event()
            inspect = authority.receipt
            async def observed(*args, **kwargs):
                result = await inspect(*args, **kwargs)
                if not kwargs.get('input_id') and result.status == 'queued':
                    armed.set()
                return result
            with monkeypatch.context() as changes:
                changes.setattr(authority, 'receipt', observed)
                job = asyncio.create_task(resume_private_completion(
                    authority, actor, ref, input_id='persisted', existing_only=False, wait_seconds=20))
                try:
                    await asyncio.wait_for(armed.wait(), timeout=5)
                    assert not job.done()
                    await authority._drain(ref)
                    assert await asyncio.wait_for(job, timeout=5) == 'queued'
                finally:
                    job.cancel()
                    await asyncio.gather(job, return_exceptions=True)
        else:
            assert await resume_private_completion(authority, actor, ref, input_id='persisted',
                                                   existing_only=False) == 'queued'
        # Simulate losing the notification acknowledgment before the note drains.
        runner, authority, next_ref, actor = await _fresh_authority(authority, tmp_path, monkeypatch)
        last = _record_turns(runner)
        assert await resume_private_completion(authority, actor, ref, input_id='persisted') == 'existing'
        await authority._drain(ref)
        phone = _connection(authority)
        try:
            page = await _page(phone, ref.session_id, order='oldest', **FLAGS)
            note, = _noted(page['rows'])
            assert note['delivery']['kind'] == 'private'
            assert source.admission_id not in json.dumps(note)
            assert 'private_watch_v1' not in json.dumps(page)
        finally:
            await phone.close()
        assert (await authority.receipt(actor, ref, input_id='persisted')).admission_id == source.admission_id
        assert turns + after + last == ['one request only']
    finally:
        close_stores_under(tmp_path)


@pytest.mark.asyncio
async def test_owner_question_and_note_are_inert_durable_and_replayable(tmp_path, monkeypatch):
    from gateway.session_private_producers import admit_owner_message

    runner, authority, ref, actor = await _local(tmp_path, monkeypatch)
    turns = _record_turns(runner)
    notice = dict(author='hermes', source_id='event-1', kind='note', text='https://example.invalid/link')
    question = dict(author='kat', source_id='event-1', kind='question', text='Allow once? /approve')
    async def submit(**options):
        return await admit_owner_message(authority, actor, ref, **options)
    try:
        with pytest.raises(AuthorityRefusal):
            await submit(**notice, existing_only=True)
        assert await submit(**notice) == 'queued'
        assert sorted(await asyncio.gather(submit(**question), submit(**question))) == ['existing', 'queued']
        for conflict in ({'kind':'note'}, {'text':'different'}):
            with pytest.raises(AuthorityRefusal, match='admission_conflict'):
                await submit(**{**question, **conflict})
        for invalid in ({'kind':'approve'}, {'author':'unauthorized'}, {'source_id':'../other'},
                        {'text':'\u202ebad'}, {'text':' '}, {'text':'x'*8193}):
            with pytest.raises(AuthorityRefusal):
                await submit(**{**question, **invalid})
        with pytest.raises(AuthorityRefusal):
            await admit_owner_message(authority, replace(actor, subject='other'), ref, **question)
        runner, authority, ref, actor = await _fresh_authority(authority, tmp_path, monkeypatch)
        after = _record_turns(runner)
        assert await submit(**notice, existing_only=True) == 'existing'
        assert await submit(**question, existing_only=True) == 'existing'
        await authority._drain(ref)
        phone = _connection(authority)
        try:
            rows = _noted((await _page(phone, ref.session_id, order='oldest', **FLAGS))['rows'])
            assert {q['text'] for q in rows} == {'Question from Kat\n'+question['text'],
                                                 'Note from Hermes\n'+notice['text']}
            assert len(rows) == len({q['delivery']['id'] for q in rows}) == 2
            assert 'event-1' not in json.dumps(rows)
        finally:
            await phone.close()
        assert not turns and not after
    finally:
        close_stores_under(tmp_path)


@pytest.mark.asyncio
@pytest.mark.parametrize('success', [True, False])
async def test_scheduled_status_needs_exact_frozen_origin_and_settled_ledgers(tmp_path, monkeypatch, success):
    from cron import jobs, executions
    from gateway import run, session_cron
    from gateway.session_private_producers import admit_scheduled_status

    runner, authority, ref, actor = await _local(tmp_path, monkeypatch)
    turns = _record_turns(runner)
    native = authority.persistence.admissions
    origin = {'platform':'local', 'chat_id':ref.session_id}
    job = {'id':'demo-job', 'prompt':'PRIVATE JOB PROMPT', 'model':'fixture', 'deliver':'origin', 'origin':origin}
    monkeypatch.setattr(jobs, 'get_job', lambda jid: job)
    monkeypatch.setattr(run, '_load_gateway_config', lambda: {'model':{}, 'platform_toolsets':{'cli':[]}})
    async def prepare():
        fire = executions.create_execution(job['id'], source='builtin')
        key = fire['id']
        executions.mark_execution_running(key)
        run_receipt = await session_cron.operation(authority, 'submit',
            {'job_id':job['id'], 'request_id':key, 'extra_prompt':None})
        claim = native.claim(epoch=authority.epoch, session_id=run_receipt['session_id'])
        assert claim.admission_id == run_receipt['admission_id']
        native.settle(epoch=authority.epoch, admission_id=claim.admission_id, generation=claim.generation,
                      outcome='completed' if success else 'failed')
        return key
    async def status(key, **args):
        return await admit_scheduled_status(authority, actor, ref, job_id=job['id'], execution_id=key, **args)
    try:
        key = await prepare()
        with pytest.raises(AuthorityRefusal):
            await status(key)
        executions.finish_execution(key, success=success, error='PRIVATE ERROR')
        with pytest.raises(AuthorityRefusal):
            await status(key, existing_only=True)
        assert await status(key) == 'queued'
        assert await status(key) == 'existing'
        assert await status(key, existing_only=True) == 'existing'
        with pytest.raises(AuthorityRefusal):
            await status('f'*32)
        with pytest.raises(AuthorityRefusal):
            await admit_scheduled_status(authority, actor, ref, job_id='mismatch', execution_id=key)
        origin['chat_id'] = 'elsewhere'
        other = await prepare()
        executions.finish_execution(other, success=success)
        origin['chat_id'] = ref.session_id
        with pytest.raises(AuthorityRefusal, match='permission_denied'):
            await status(other)
        mismatch = await prepare()
        executions.finish_execution(mismatch, success=not success)
        with pytest.raises(AuthorityRefusal):
            await status(mismatch)
        await authority._drain(ref)
        phone = _connection(authority)
        try:
            note, = _noted((await _page(phone, ref.session_id, order='oldest', **FLAGS))['rows'])
            assert ('finished' if success else 'reported a failure') in note['text']
            assert all(field not in json.dumps(note) for field in ('PRIVATE', key, 'demo-job'))
            assert note['delivery']['kind'] == 'private' and turns == []
        finally:
            await phone.close()
    finally:
        close_stores_under(tmp_path)


@pytest.mark.asyncio
async def test_recovered_unknown_does_not_repeat_work_or_issue_a_notice(tmp_path, monkeypatch):
    from gateway.session_private_watch import resume_private_completion

    runner, authority, ref, actor = await _local(tmp_path, monkeypatch)
    try:
        source = await authority.submit(actor, Submission('lost', ref, {'text':'lost work'}, 'queue'),
                                        _watch_completion=True)
        claimed = authority.persistence.admissions.claim(epoch=authority.epoch, session_id=ref.session_id)
        assert claimed.admission_id == source.admission_id
        runner, authority, ref, actor = await _fresh_authority(authority, tmp_path, monkeypatch)
        turns = _record_turns(runner)
        assert (await authority.receipt(actor, ref, input_id='lost')).status == 'unknown'
        for existing in (True, False):
            with pytest.raises(AuthorityRefusal):
                await resume_private_completion(authority, actor, ref, input_id='lost',
                                                wait_seconds=0, existing_only=existing)
        assert not turns and len(authority.persistence.admissions.list(
            session_id=ref.session_id, pending_only=False)) == 1
    finally:
        close_stores_under(tmp_path)
