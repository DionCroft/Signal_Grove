"""Native hook, exact receipt, scope and bounded journal tests."""
from __future__ import annotations

import asyncio
import json
from threading import Event
from types import SimpleNamespace

import pytest

from agent import tool_executor
from gateway import session_finite
from gateway.run_turn_runner import TurnRunner
from gateway.session_contract import Submission
from gateway.session_controls import AuthorityConnection
from gateway.session_tool_activity import LocalToolActivity
from persistence.sqlite.authority import _admission_activity, _admission_tool_activity
from tests.gateway.test_prompt_queued_controls import _call, _connection
from tests.gateway.test_session_authority_cancel_settlement import REF, _authority
from tools import file_tools
from tools.file_operations import ShellFileOperations
from tools.file_tools import read_file_tool


async def page(conn, **fields):
    response = await _call(conn, 'prompt.receipt', **fields)
    assert 'error' not in response, response
    return response['result']


@pytest.mark.asyncio
async def test_real_read_tool_callbacks_and_v2_shared_order(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    authority.runner.session_authority = authority
    reader = _connection(authority)
    tool_started, allow_return = Event(), Event()
    local_path = tmp_path / 'fixture-private-path.txt'
    local_path.write_text('fixture-only-read-content\n', encoding='utf-8')
    # Windows normally uses a shell here. Exercise the same production native
    # read implementation used on the Pi, keeping this fixture shell-free.
    local_ops = ShellFileOperations(SimpleNamespace(cwd=str(tmp_path), uses_host_filesystem=True))
    monkeypatch.setattr(local_ops, '_native_read_enabled', lambda: True)
    monkeypatch.setattr(file_tools, '_get_file_ops', lambda task_id: local_ops)
    phase_times = iter((1797145604000, 1797145603000, 1797145601000))
    monkeypatch.setattr(_admission_activity, 'time_ns', lambda: next(phase_times) * 1_000_000)
    monkeypatch.setattr(_admission_tool_activity, 'time_ns', lambda: 1797145602000 * 1_000_000)

    async def execute(owner, ref, record):
        ctx = SimpleNamespace(source=owner.sessions['s'].source, session_id='s', agent_holder=[None],
                              _voice_ack_guild=[None], _native_slack_task_cards=False, progress_mode='off')
        turn = TurnRunner(owner.runner, ctx)
        assert turn._approval_owner == (owner, 's', record['generation'])
        agent = SimpleNamespace(tool_progress_callback=None, quiet_mode=True, _touch_activity=lambda _: None,
                                _checkpoint_mgr=SimpleNamespace(enabled=False),
                                tool_start_callback=turn.combined_tool_start_callback,
                                tool_complete_callback=turn.combined_tool_complete_callback)
        ctx.agent_holder[0] = agent
        owner.adopt_agent('s', record['generation'], agent)
        call = tool_executor._ToolCallRef('read_file', {'path': str(local_path)}, 'fixture-task',
                                          'fixture-private-provider-id', [])

        def native_call():
            tool_executor._begin_tool_execution(agent, call, None)
            tool_started.set()
            assert allow_return.wait(10)
            result = read_file_tool(path=str(local_path), task_id=call.task_id)
            assert 'fixture-only-read-content' in result, result
            tool_executor._emit_tool_complete_and_risk(agent, call, result, None, False)
            # Same callback replay must not append a duplicate.
            tool_executor._emit_tool_complete_and_risk(agent, call, result, None, False)
            return 'fixture result'

        return await asyncio.to_thread(native_call)

    monkeypatch.setattr(session_finite, 'execute_finite_admission', execute)
    with store:
        description = await reader.dispatch({'id': 1, 'method': 'runtime.describe', 'params': {}})
        assert {'admission-activity-v1', 'admission-activity-v2'} <= set(description['result']['capabilities'])
        response = await _call(reader, 'prompt.submit', input_id='fixture-tool', text='fixture prompt')
        admission_id = response['result']['admission_id']
        try:
            assert await asyncio.to_thread(tool_started.wait, 10)
            running = await page(reader, input_id='fixture-tool', activity_v2_after=0)
            assert running['status'] == 'started'
            assert [row['kind'] for row in running['activity_v2']] == ['admitted', 'claimed', 'tool_started']
            assert [row['sequence'] for row in running['activity_v2']] == [128, 256, 257]
        finally:
            allow_return.set()
        task = authority.sessions['s'].task
        if task is not None:
            await asyncio.wait_for(task, 10)

        final = await page(reader, admission_id=admission_id, activity_v2_after=0)
        rows = final['activity_v2']
        assert final['status'] == 'terminal'
        assert [row['kind'] for row in rows] == ['admitted', 'claimed', 'tool_started', 'tool_completed', 'terminal']
        assert [row['sequence'] for row in rows] == [128, 256, 257, 258, 384]
        assert [row['recorded_at_ms'] for row in rows] == [
            1797145604000, 1797145603000, 1797145602000, 1797145602000, 1797145601000]
        assert rows[2]['step_id'] == rows[3]['step_id'] and len(rows[2]['step_id']) == 32
        assert rows[2]['tool'] == rows[3]['tool'] == 'read_file'
        assert sorted(rows[2]) == sorted(('event_id', 'sequence', 'kind', 'step_id', 'tool',
                                         'authority_epoch', 'execution_generation', 'recorded_at_ms'))
        wire = json.dumps(rows)
        assert all(marker not in wire for marker in (
            'fixture-only-read-content', 'fixture-private-path', 'fixture-private-provider-id', str(tmp_path)))

        second = AuthorityConnection(authority, object(), {'user_id': 'human'})
        resumed = await page(second, admission_id=admission_id, activity_v2_after=257)
        assert resumed['activity_v2'] == rows[3:]
        assert (await page(second, admission_id=admission_id, activity_v2_after=384))['activity_v2'] == []
        older = await page(second, admission_id=admission_id, activity_after=0)
        assert [row['sequence'] for row in older['activity']] == [1, 2, 3]
        assert [row['event_id'] for row in older['activity']] == [rows[i]['event_id'] for i in (0, 1, 4)]
        assert 'activity_v2' not in older and 'activity' not in final
        other = AuthorityConnection(authority, object(), {'user_id': 'another-principal'})
        assert not (await page(other, admission_id=admission_id, activity_v2_after=0))['activity_v2']
        both = await _call(reader, 'prompt.receipt', admission_id=admission_id, activity_after=0, activity_v2_after=0)
        assert both['error']['data']['reason'] == 'invalid_params'


@pytest.mark.asyncio
async def test_native_tool_scope_retry_last_completion_slot_and_stale_epoch(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    reader = _connection(authority)
    monkeypatch.setattr(authority, '_schedule', lambda ref: None)
    tracker = LocalToolActivity()
    actor = object()
    with store:
        first = await authority.submit(reader.actor, Submission('cap-run', REF, {'text': 'fixture'}, 'queue'))
        native_claim = store.admissions.claim(epoch=authority.epoch, session_id='s')
        row = {
            'generation': native_claim.generation, 'admission_id': native_claim.admission_id,
            'payload': native_claim.payload}
        authority._stamp_claim(REF, authority.sessions['s'], row)
        owner = authority, 's', native_claim.generation
        tracker.observe(owner, actor, 'before-adoption', 'read_file', 'tool_started')
        authority.adopt_agent('s', native_claim.generation, actor)
        tracker.observe(owner, object(), 'other-agent', 'read_file', 'tool_started')
        tracker.observe(owner, actor, 'private-name', 'unknown-secret-tool', 'tool_started')
        tracker.observe(owner, actor, 'missing-start', 'read_file', 'tool_completed')
        for index in range(33):
            tracker.observe(owner, actor, str(index), 'search_files', 'tool_started')
        for index in range(33):
            tracker.observe(owner, actor, str(index), 'search_files', 'tool_completed')
        cursor, evidence = 0, []
        while True:
            reply = await page(reader, admission_id=first.admission_id, activity_v2_after=cursor)
            batch = reply['activity_v2']
            assert len(batch) <= 25
            if not batch:
                break
            evidence.extend(batch)
            cursor = batch[-1]['sequence']
        assert len(evidence) == 66
        assert [row['kind'] for row in evidence[2:34]] == ['tool_started'] * 32
        assert [row['kind'] for row in evidence[34:]] == ['tool_completed'] * 32
        assert {row['step_id'] for row in evidence[2:34]} == {row['step_id'] for row in evidence[34:]}
        assert evidence[-1]['sequence'] == 320

        # A still-started old row cannot accept new callbacks after owner epoch rollover.
        store.runtime.begin_epoch(instance_id='new-owner')
        stale_tracker = LocalToolActivity()
        stale_tracker.observe(owner, actor, 'post-restart-call', 'read_file', 'tool_started')
        stale = await page(reader, admission_id=first.admission_id, activity_v2_after=cursor)
        assert stale['activity_v2'] == []


def test_stale_epoch_fence_before_cap(tmp_path, monkeypatch):
    import asyncio

    async def run():
        store, authority = _authority(tmp_path, monkeypatch)
        reader = _connection(authority)
        monkeypatch.setattr(authority, '_schedule', lambda ref: None)
        tracker = LocalToolActivity()
        with store:
            admitted = await authority.submit(reader.actor, Submission('stale-run', REF, {'text': 'fixture'}, 'queue'))
            claim = store.admissions.claim(epoch=authority.epoch, session_id='s')
            authority._stamp_claim(REF, authority.sessions['s'], {
                'generation': claim.generation, 'admission_id': claim.admission_id, 'payload': claim.payload})
            actor = object()
            authority.adopt_agent('s', claim.generation, actor)
            store.runtime.begin_epoch(instance_id='next-owner')
            tracker.observe((authority, 's', claim.generation), actor, 'stale-id', 'read_file', 'tool_started')
            found = await page(reader, admission_id=admitted.admission_id, activity_v2_after=0)
            assert [entry['kind'] for entry in found['activity_v2']] == ['admitted', 'claimed']

    asyncio.run(run())
