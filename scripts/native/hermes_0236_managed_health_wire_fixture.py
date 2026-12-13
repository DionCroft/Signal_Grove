"""Use the verified managed control clock through the real attached-health authority read."""
from types import SimpleNamespace

import pytest

from agent.managed_worker import CONTROL_PONG
from gateway.session_managed_heartbeat import ManagedControlHeartbeat
from hermes_0236_admission_health_fixture import claim, health
from hermes_0236_admission_latest_activity_fixture import enqueue, peer
from tests.gateway.test_prompt_queued_controls import _call, _connection
from tests.gateway.test_session_authority_cancel_settlement import _authority


@pytest.mark.asyncio
async def test_managed_heartbeat_read_distinguishes_reply_race_stale_and_recovery(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    owner = _connection(authority)
    viewer = peer(authority)
    foreign = peer(authority, 'other-owner')
    monkeypatch.setattr(authority, '_schedule', lambda ref: None)
    clock = [10, 1_797_151_000_000]

    with store:
        queued = await enqueue(authority, owner, 'managed-heartbeat')
        row = claim(store, authority)
        heartbeat = ManagedControlHeartbeat(row.admission_id, authority.epoch, row.generation,
                                            monotonic=lambda: clock[0], clock_ns=lambda: clock[1] * 1_000_000)
        from threading import Event
        worker = SimpleNamespace(control_heartbeat=heartbeat, stop=Event(), closed=Event())
        authority._managed_workers = {'s': worker}
        authority.adopt_agent('s', row.generation, worker)
        assert await health(viewer, row.admission_id) is None
        challenge = heartbeat.challenge()
        heartbeat.receive({'type': CONTROL_PONG, 'nonce': '0' * 32})
        assert await health(viewer, row.admission_id) is None
        echo = {'type': CONTROL_PONG, 'nonce': challenge['nonce']}
        heartbeat.receive(echo)
        first = await health(viewer, row.admission_id)
        assert first['source'] == 'worker_control' and first['observation'] == 1
        assert first['admission_id'] == queued.admission_id and first['sequence'] == queued.sequence
        assert first['execution_generation'] == row.generation and first['recovered_at_ms'] is None
        assert (await _call(foreign, 'prompt.activity.health', admission_id=row.admission_id))['error']['data']['reason'] == 'not_found'

        clock[0] += 61
        clock[1] += 61_000
        heartbeat.receive(echo)
        again = peer(authority)
        assert await health(again, row.admission_id) == first | {'age_ms': 61_000}
        resumed = heartbeat.challenge()
        heartbeat.receive({'type': CONTROL_PONG, 'nonce': resumed['nonce']})
        recovered = await health(again, row.admission_id)
        assert recovered == first | {'observation': 2, 'observed_at_ms': clock[1], 'recovered_at_ms': clock[1]}
        worker.stop.set()
        assert await health(again, row.admission_id) is None
