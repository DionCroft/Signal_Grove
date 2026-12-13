"""Focused proofs for the private managed control heartbeat."""
from io import BytesIO
import queue
from threading import Event
from types import SimpleNamespace

import pytest

from agent.managed_worker import (
    ACTIVITY_FRAME, CONTROL_HEARTBEAT, CONTROL_PING, CONTROL_PONG, WorkerChannel, WorkerControls,
    encode_frame, read_frame,
)
from gateway import session_managed_worker as managed
from gateway.session_managed_heartbeat import ManagedControlHeartbeat


class Clock:
    monotonic_value = 100
    wall_value = 1_800_000_000_000_000_000

    def now(self):
        return self.monotonic_value

    def wall(self):
        return self.wall_value

    def advance(self, seconds):
        self.monotonic_value += seconds
        self.wall_value += int(seconds * 1_000_000_000)


def watch(clock):
    return ManagedControlHeartbeat("fixture-admission", 2, 3, monotonic=clock.now, clock_ns=clock.wall)


def echo(probe):
    return {"type": CONTROL_PONG, "nonce": probe["nonce"]}


def test_exact_one_fresh_reply_then_stale_and_recovered_with_clock_step():
    clock = Clock()
    monitor = watch(clock)
    assert monitor.sample().state == "unobserved"
    assert monitor.sample().observation == 0
    first = monitor.challenge()
    assert monitor.challenge() is None
    monitor.receive(first)  # an input challenge is not a response
    monitor.receive({"type": CONTROL_PONG, "nonce": "0" * 32})
    monitor.receive({**echo(first), "extra": True})
    assert monitor.sample().observation == 0
    monitor.receive(echo(first))
    monitor.receive(echo(first))
    assert monitor.sample().observation == 1
    prior = monitor.sample().observed_at_ms
    clock.advance(15)
    second = monitor.challenge()
    assert second["nonce"] != first["nonce"]
    clock.advance(15)
    monitor.receive(echo(second))  # even before the next challenge, this response has expired
    assert monitor.sample().observation == 1
    clock.advance(30)
    timed_out = monitor.sample()
    assert timed_out.state == "stale" and timed_out.age_ms == 60_000
    assert timed_out.observed_at_ms == prior and timed_out.recovered_at_ms is None

    clock.wall_value -= 90_000_000_000  # the wall clock can step while owner elapsed time remains monotonic
    fresh = monitor.challenge()
    monitor.receive(echo(second))
    assert monitor.sample().state == "stale"
    monitor.receive(echo(fresh))
    recovered = monitor.sample()
    assert recovered.state == "responsive" and recovered.age_ms == 0
    assert recovered.observation == 2 and recovered.observed_at_ms < prior
    assert recovered.recovered_at_ms == recovered.observed_at_ms
    clock.advance(15)
    monitor.receive(echo(monitor.challenge()))
    newer = monitor.sample()
    assert newer.observation == 3 and newer.recovered_at_ms == recovered.recovered_at_ms


def test_responsiveness_fences_exact_live_reservation_and_hides_stopped_worker():
    clock = Clock()
    heartbeat = watch(clock)
    worker = SimpleNamespace(control_heartbeat=heartbeat, stop=Event(), closed=Event())
    authority = SimpleNamespace(retiring=False, epoch=2, executing={"fixture-chat": 3},
                                _managed_workers={"fixture-chat": worker})
    method = managed.managed_worker_responsiveness
    valid = dict(session_id="fixture-chat", admission_id="fixture-admission", epoch=2, generation=3)
    assert method(authority, **valid).observation == 0
    for field, value in (("session_id", "other-chat"), ("admission_id", "other-admission"),
                         ("epoch", 8), ("generation", 2)):
        assert method(authority, **{**valid, field: value}) is None
    heartbeat.receive(echo(heartbeat.challenge()))
    assert method(authority, **valid).observation == 1
    worker.stop.set()
    assert method(authority, **valid) is None
    worker.stop.clear()
    authority.executing["fixture-chat"] = 4
    assert method(authority, **valid) is None
    authority.executing["fixture-chat"] = 3
    authority.retiring = True
    assert method(authority, **valid) is None
    authority.retiring = False
    worker.closed.set()
    assert method(authority, **valid) is None


@pytest.mark.parametrize("negotiated", (False, True))
def test_worker_control_reader_accepts_only_negotiated_valid_diagnostics(negotiated):
    heartbeat = watch(Clock())
    challenge = heartbeat.challenge()
    stream = BytesIO(encode_frame({**challenge, "extra": 1}) + encode_frame(challenge)
                    + encode_frame({"type": "finish"}))
    output = BytesIO()
    controls = WorkerControls(WorkerChannel(output), "fixture-route", stream, control_heartbeat=negotiated)
    controls.reader.join(timeout=5)
    assert controls.finish.is_set() and not controls.stopped.is_set()
    if negotiated:
        output.seek(0)
        assert read_frame(output) == echo(challenge)
        assert not output.read()
    else:
        assert not output.getvalue()
    assert managed.CONTROL_HEARTBEAT == CONTROL_HEARTBEAT


def test_pong_is_filtered_without_moving_the_existing_turn_watchdog():
    heartbeat = watch(Clock())
    challenge = heartbeat.challenge()
    next_frame = {"type": "delta", "text": "synthetic progress"}
    stdout = BytesIO(encode_frame(echo(challenge)) + encode_frame(next_frame))
    worker = managed.ManagedWorker(SimpleNamespace(stdout=stdout))
    worker.control_heartbeat = heartbeat
    baseline = worker.last_frame_at
    assert worker._read_turn_frame() == next_frame
    assert heartbeat.sample().observation == 1
    assert worker.last_frame_at == baseline
    worker.process.stdout = BytesIO(encode_frame(ACTIVITY_FRAME) + encode_frame(next_frame))
    assert worker._read_turn_frame() == next_frame
    assert worker.last_frame_at >= baseline


def test_writer_prioritizes_regular_control_and_ignores_optional_write_error():
    worker = managed.ManagedWorker(SimpleNamespace())
    worker.control_heartbeat = watch(Clock())
    regular = {"type": "clarify", "prompt_id": "fixture-review", "value": "fixture choice"}
    attempted = []

    class Chores:
        def get(self, timeout):
            assert timeout == .5
            if not attempted:
                return regular
            if len(attempted) == 1:
                raise queue.Empty()
            assert not worker.closed.is_set()
            worker.closed.set()
            raise queue.Empty()

    def send(frame):
        attempted.append(frame)
        if frame.get("type") == CONTROL_PING:
            raise OSError("isolated pipe fixture refused an advisory write")

    worker.commands = Chores()
    worker.send = send
    worker._write_controls()
    assert attempted[0] == regular and attempted[1]["type"] == CONTROL_PING
    assert not worker.stop.is_set()
