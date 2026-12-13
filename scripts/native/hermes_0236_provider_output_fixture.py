"""Provider progress is output-driven and bound to exactly the adopted execution."""
from threading import RLock
from types import SimpleNamespace

from agent.chat_completion_helpers import _StreamingCall
from gateway import run_turn_runner


def capture_owner(agent, generation=3):
    stream = SimpleNamespace(lock=RLock(), execution={
        "authority_epoch": 2, "execution_generation": generation, "admission_id": "one-admission",
    })
    live = SimpleNamespace(event_stream=stream)
    events = []
    authority = SimpleNamespace(epoch=2, sessions={"fixture-chat": live},
                                executing={"fixture-chat": generation},
                                adopted={"fixture-chat": (generation, agent)},
                                note_admission_progress=lambda *args: events.append(args))
    runner = object.__new__(run_turn_runner.TurnRunner)
    runner._approval_owner = (authority, "fixture-chat", generation)
    return runner, authority, stream, events


def test_real_text_boundary_drops_blank_reasoning_tool_and_nonstream_replay():
    events, delivered = [], []
    agent = SimpleNamespace(
        _gateway_provider_output_observer=lambda: events.append("output"),
        _fire_reasoning_delta=lambda text: None,
        _fire_tool_gen_started=lambda name: None,
        _fire_stream_delta=lambda text: delivered.append(text),
    )
    stream = _StreamingCall(agent, {}, None)
    stream._emit_text("")
    stream._emit_text("  \n")
    stream._emit_reasoning("Private thought")
    stream._emit_tool_started("read_file")
    stream._replay_final_response(SimpleNamespace(
        choices=[SimpleNamespace(message=SimpleNamespace(content="Replayed already finished"))]))
    assert not events
    stream._emit_text("Live content")
    assert events == ["output"]
    assert delivered[-1] == "Live content"


def test_exact_current_provider_callback_and_monotonic_coalescing(monkeypatch):
    agent = object()
    runner, authority, stream, events = capture_owner(agent)
    clock = [0]
    monkeypatch.setattr(run_turn_runner, "time", SimpleNamespace(monotonic=lambda: clock[0]))
    observe = runner._bind_provider_output_observer(agent)
    authority.adopted.clear()
    observe()
    authority.adopted["fixture-chat"] = (3, object())
    observe()
    authority.adopted["fixture-chat"] = (3, agent)
    stream.execution["authority_epoch"] = 1
    observe()
    stream.execution["authority_epoch"] = 2
    stream.execution["admission_id"] = None
    observe()
    stream.execution["admission_id"] = "one-admission"
    assert not events

    observe()
    assert events == [("fixture-chat", 3, "provider_output")]
    clock[0] = 9.99
    observe()
    assert len(events) == 1
    clock[0] = 10
    observe()
    assert len(events) == 2
    clock[0] = 20
    authority.executing["fixture-chat"] = 4
    observe()
    assert len(events) == 2


def test_old_stream_cannot_use_new_observer_on_the_same_reused_agent():
    agent = SimpleNamespace(_fire_stream_delta=lambda text: None)
    runner, authority, event_stream, events = capture_owner(agent)
    agent._gateway_provider_output_observer = runner._bind_provider_output_observer(agent)
    previous_request = _StreamingCall(agent, {}, None)
    previous_request._emit_text("old valid")
    active_generation = 4
    authority.executing["fixture-chat"] = active_generation
    authority.adopted["fixture-chat"] = (active_generation, agent)
    event_stream.execution["execution_generation"] = active_generation
    event_stream.execution["admission_id"] = "another-admission"
    runner._approval_owner = (authority, "fixture-chat", active_generation)
    agent._gateway_provider_output_observer = runner._bind_provider_output_observer(agent)
    previous_request._emit_text("late output from old stream")
    assert events == [("fixture-chat", 3, "provider_output")]
    request = _StreamingCall(agent, {}, None)
    request._emit_text("new valid")
    assert events == [("fixture-chat", 3, "provider_output"), ("fixture-chat", 4, "provider_output")]


def test_sensor_failure_cannot_interrupt_response_delivery():
    delivered = []
    def unavailable():
        raise RuntimeError("fixture sensor unavailable")
    agent = SimpleNamespace(_gateway_provider_output_observer=unavailable, _fire_stream_delta=delivered.append)
    _StreamingCall(agent, {}, None)._emit_text("reply still arrives")
    assert delivered == ["reply still arrives"]
