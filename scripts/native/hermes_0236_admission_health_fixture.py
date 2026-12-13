"""Test exact privacy, monotonic age, recovery, and lifecycle fences for a health sample."""
import asyncio
from threading import Event

import pytest

from gateway import session_authority
from gateway.session_authority import LiveSession
from hermes_0236_admission_latest_activity_fixture import enqueue, peer
from tests.fixtures.storage_seed import seed_session
from tests.gateway.test_prompt_queued_controls import _call, _connection
from tests.gateway.test_session_authority_cancel_settlement import REF, _authority


HEALTH = 'prompt.activity.health'


async def health(link, admission_id, **fields):
    response = await _call(link, HEALTH, admission_id=admission_id, **fields)
    assert set(response['result']) == {'sample'}
    return response['result']['sample']


def claim(store, authority):
    row = store.admissions.claim(epoch=authority.epoch, session_id='s')
    authority._stamp_claim(REF, authority.sessions['s'], {
        'generation': row.generation, 'admission_id': row.admission_id, 'payload': row.payload,
    })
    return row


@pytest.mark.asyncio
async def test_model_output_uses_a_monotonic_exact_run_age_without_advancing_the_journal(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    owner = _connection(authority)
    viewer = peer(authority)
    monkeypatch.setattr(authority, '_schedule', lambda ref: None)
    clock = [10_000, 1_797_150_000_000]  # Monotonic and wall milliseconds, moved independently.
    monkeypatch.setattr(session_authority, 'monotonic_ns', lambda: clock[0] * 1_000_000)
    monkeypatch.setattr(session_authority, 'time_ns', lambda: clock[1] * 1_000_000)

    with store:
        queued = await enqueue(authority, owner, 'quiet-provider')
        admission_id = queued.admission_id
        assert await health(viewer, admission_id) is None
        row = claim(store, authority)
        authority.note_admission_progress('s', row.generation, 'provider_output')
        assert await health(viewer, admission_id) is None
        authority.adopt_agent('s', row.generation, object())
        authority.note_admission_progress('s', row.generation, 'timer_tick')
        authority.note_admission_progress('s', row.generation + 1, 'provider_output')
        assert await health(viewer, admission_id) is None

        before = (await _call(viewer, 'prompt.receipt', admission_id=admission_id, activity_v2_after=0))['result']
        authority.note_admission_progress('s', row.generation, 'provider_output')
        first = await health(viewer, admission_id)
        assert first == {
            'admission_id': admission_id, 'sequence': queued.sequence,
            'ref': {'session_id': 's', 'profile_id': REF.profile_id}, 'authority_epoch': authority.epoch,
            'execution_generation': row.generation, 'source': 'provider_output', 'observation': 1,
            'observed_at_ms': clock[1], 'age_ms': 0, 'recovered_at_ms': None,
        }
        clock[0] += 60_001
        clock[1] -= 15_000  # A wall adjustment cannot rejuvenate the sample or set the threshold.
        stale = await health(viewer, admission_id)
        assert stale == (first | {'age_ms': 60_001})
        assert await health(viewer, admission_id) == stale

        # Another authenticated client sees the same observation before the same run resumes.
        reopened = peer(authority)
        assert await health(reopened, admission_id) == stale
        authority.note_admission_progress('s', row.generation, 'provider_output')
        recovered = await health(reopened, admission_id)
        assert recovered == (first | {'observation': 2, 'observed_at_ms': clock[1], 'recovered_at_ms': clock[1]})
        assert (await _call(viewer, 'prompt.receipt', admission_id=admission_id, activity_v2_after=0))['result'] == before
        clock[0] += 86_401_000
        assert (await health(reopened, admission_id))['age_ms'] == 86_400_000
        authority.executing.pop('s')
        authority.note_admission_progress('s', row.generation, 'provider_output')
        assert await health(viewer, admission_id) is None


@pytest.mark.asyncio
async def test_only_an_attached_exact_owner_can_read_health(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    owner = _connection(authority)
    other = peer(authority, 'another-principal', capabilities=['session:submit', 'session:control'])
    unattached = peer(authority, attached=False)
    read_only = peer(authority, capabilities=['session:read'])
    monkeypatch.setattr(authority, '_schedule', lambda ref: None)
    from gateway import session_local_adoption

    def refuse_side_effect(*args):
        raise AssertionError('Unexpected adoption or profile routing')

    monkeypatch.setattr(type(owner), '_sibling_for', refuse_side_effect)
    monkeypatch.setattr(session_local_adoption, 'adopt_before_restore', refuse_side_effect)
    with store:
        queued = await enqueue(authority, owner, 'exact-owner')
        row = claim(store, authority)
        authority.adopt_agent('s', row.generation, object())
        authority.note_admission_progress('s', row.generation, 'provider_output')
        seed_session(store, 'other-session', 'test')
        authority.sessions['other-session'] = LiveSession(authority.sessions['s'].source, 'other-route')
        owner.subscriptions['other-session'] = object()

        for link, params, reason in (
            (unattached, {}, 'not_found'),
            (other, {}, 'not_found'),
            (read_only, {}, 'permission_denied'),
            (owner, {'session_id': 'other-session'}, 'not_found'),
            (owner, {'session_id': ''}, 'invalid_params'),
            (owner, {'session_id': 8}, 'invalid_params'),
            (owner, {'profile': 'elsewhere'}, 'invalid_params'),
            (owner, {'health_after': 1}, 'invalid_params'),
        ):
            result = await _call(link, HEALTH, admission_id=queued.admission_id, **params)
            assert result['error']['data']['reason'] == reason, result
        for invalid in ('', 9, 'x' * 129):
            reply = await _call(owner, HEALTH, admission_id=invalid)
            assert reply['error']['data']['reason'] == 'invalid_params'
        assert (await health(owner, queued.admission_id))['source'] == 'provider_output'

        # Exact SQLite owner epoch tells a still-running older instance to withhold its sample.
        store.runtime.begin_epoch(instance_id='new-owner')
        assert await health(owner, queued.admission_id) is None


@pytest.mark.asyncio
async def test_detach_during_health_read_discards_the_sample(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    owner = _connection(authority)
    monkeypatch.setattr(authority, '_schedule', lambda ref: None)
    entered, release = Event(), Event()
    repo = type(store.admissions)
    original_get = repo.get

    def hold(self, **request):
        entered.set()
        assert release.wait(10)
        return original_get(self, **request)

    with store:
        queued = await enqueue(authority, owner, 'detach-exact-run')
        row = claim(store, authority)
        authority.adopt_agent('s', row.generation, object())
        authority.note_admission_progress('s', row.generation, 'provider_output')
        monkeypatch.setattr(repo, 'get', hold)
        read = asyncio.create_task(_call(owner, HEALTH, admission_id=queued.admission_id))
        try:
            assert await asyncio.to_thread(entered.wait, 10)
            owner.subscriptions['s'] = object()
        finally:
            release.set()
        assert (await asyncio.wait_for(read, 10))['error']['data']['reason'] == 'not_found'


@pytest.mark.asyncio
async def test_hidden_admission_has_no_health_read(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    owner = _connection(authority)
    monkeypatch.setattr(authority, '_schedule', lambda ref: None)
    with store:
        queued = await enqueue(authority, owner, 'hidden-run', hidden=True)
        row = claim(store, authority)
        authority.adopt_agent('s', row.generation, object())
        authority.note_admission_progress('s', row.generation, 'provider_output')
        assert (await _call(owner, HEALTH, admission_id=queued.admission_id))['error']['data']['reason'] == 'not_found'
