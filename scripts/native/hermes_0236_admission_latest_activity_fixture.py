"""Exact native latest-activity eligibility, authority and publication checks."""
import asyncio
from dataclasses import asdict
from threading import Event

import pytest

from gateway.session_authority import LiveSession, admission_row
from gateway.session_contract import SessionRef, Submission
from gateway.session_controls import AuthorityConnection
from persistence.sqlite.authority import _admission_activity
from tests.fixtures.storage_holder import raw_holder
from tests.fixtures.storage_seed import seed_session
from tests.gateway.test_prompt_queued_controls import _call, _connection
from tests.gateway.test_session_authority_cancel_settlement import REF, _authority


LATEST = "prompt.activity.latest"


def peer(authority, actor="human", attached=True, **claims):
    link = AuthorityConnection(authority, object(), {"user_id": actor, **claims})
    if attached:
        link.subscriptions["s"] = object()
    return link


async def discovery(link, **fields):
    envelope = await _call(link, LATEST, **fields)
    assert "error" not in envelope, envelope
    assert set(envelope["result"]) == {"receipt"}
    return envelope["result"]["receipt"]


async def enqueue(authority, link, name, *, hidden=False):
    content = {"text": "private input " + name}
    if hidden:
        content["display_kind"] = "hidden"
    return await authority.submit(link.actor, Submission(name, REF, content, "queue"))


async def cancel(authority, link, name, **kwargs):
    queued = await enqueue(authority, link, name, **kwargs)
    return await authority.cancel_queued(link.actor, REF, queued.admission_id)


@pytest.mark.asyncio
async def test_returns_newest_owned_visible_journaled_terminal_in_seq_order(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    primary = _connection(authority)
    foreign = peer(authority, "another-principal")
    other_session = SessionRef(REF.profile_id, "other-chat")
    # Discovery must ignore wall-clock order. The fixture intentionally moves backward.
    timestamps = iter(range(1797146501000, 1797146500000, -1))
    monkeypatch.setattr(_admission_activity, "time_ns", lambda: next(timestamps) * 1_000_000)
    monkeypatch.setattr(authority, "_schedule", lambda ref: None)
    with store:
        seed_session(store, other_session.session_id, "test")
        assert await discovery(primary) is None
        own_old = await cancel(authority, primary, "older-visible")
        own_latest = await cancel(authority, primary, "latest-visible")
        hidden = await cancel(authority, primary, "hidden", hidden=True)
        foreign_terminal = await cancel(authority, foreign, "same-chat-other-principal")
        mismatched = await cancel(authority, primary, "mismatched-journal")
        old_writer = await cancel(authority, primary, "missing-journal")
        steered = await cancel(authority, primary, "steering-fixture")
        pending = await enqueue(authority, primary, "newest-pending")

        def misalign(conn):
            conn.execute("UPDATE session_admissions SET intent='steer' WHERE admission_id=?", (steered.admission_id,))
            conn.execute("DELETE FROM session_admission_activity WHERE admission_id=? AND kind='terminal'",
                         (old_writer.admission_id,))
            conn.execute("UPDATE session_admission_activity SET execution_generation=781 WHERE admission_id=? AND kind='terminal'",
                         (mismatched.admission_id,))
        raw_holder(store)._execute_write(misalign)
        rows_before = store.admissions.list(session_id="s", pending_only=False)
        copied = await discovery(primary)
        assert copied == asdict(own_latest)
        assert set(copied) == {
            "admission_id", "ref", "sequence", "status", "outcome",
            "authority_epoch", "execution_generation",
        }
        assert copied["status"] == "terminal" and copied["outcome"] == "cancelled"
        assert copied["execution_generation"] is None
        assert await discovery(primary) == copied
        assert await discovery(foreign) == asdict(foreign_terminal)
        assert own_old.sequence < own_latest.sequence < hidden.sequence < pending.sequence
        authority.sessions[other_session.session_id] = LiveSession(authority.sessions["s"].source, "other-route")
        primary.subscriptions[other_session.session_id] = object()
        assert await discovery(primary, session_id=other_session.session_id) is None
        assert store.admissions.list(session_id="s", pending_only=False) == rows_before


@pytest.mark.asyncio
async def test_refuses_reattach_profile_override_and_invalid_extras_before_side_effects(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    from gateway import session_local_adoption
    reader = peer(authority)
    unattached = peer(authority, attached=False)
    read_only = peer(authority, capabilities=["session:read"])
    calls = []

    def sibling(name):
        calls.append("sibling")
        raise AssertionError("Unexpected profile routing")

    async def adopt(*args):
        calls.append("adopt")
        raise AssertionError("Unexpected storage adoption")

    monkeypatch.setattr(type(reader), "_sibling_for", lambda self, name: sibling(name))
    monkeypatch.setattr(session_local_adoption, "adopt_before_restore", adopt)

    with store:
        for link, fields, expected in (
            (unattached, {}, "not_found"),
            (reader, {"session_id": "not-attached"}, "not_found"),
            (reader, {"session_id": ""}, "invalid_params"),
            (reader, {"session_id": 42}, "invalid_params"),
            (reader, {"profile": "not-owned-home"}, "invalid_params"),
            (reader, {"include_result": True}, "invalid_params"),
            (read_only, {}, "permission_denied"),
        ):
            result = await _call(link, LATEST, **fields)
            assert result["error"]["data"]["reason"] == expected, result
        assert not calls
        assert not store.admissions.list(session_id="s", pending_only=False)


@pytest.mark.asyncio
async def test_withholds_a_committed_but_unpublished_terminal(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    primary = _connection(authority)
    monkeypatch.setattr(authority, "_schedule", lambda ref: None)
    with store:
        await cancel(authority, primary, "older")
        queued = await enqueue(authority, primary, "just-settling")
        previous = admission_row(store.admissions.get(admission_id=queued.admission_id))
        settled = await authority.cancel_queued(primary.actor, REF, queued.admission_id)
        live = authority.sessions["s"]
        with monkeypatch.context() as held:
            held.setitem(live.settling, queued.admission_id, previous)
            assert await discovery(primary) is None
        assert await discovery(primary) == asdict(settled)


@pytest.mark.asyncio
async def test_detach_before_store_returns_discards_result(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    primary = _connection(authority)
    monkeypatch.setattr(authority, "_schedule", lambda ref: None)
    started = Event()
    resume_read = Event()
    with store:
        await cancel(authority, primary, "completed-while-detaching")
        repo = type(store.admissions)
        query = repo.latest_terminal_activity

        def wait_for_detach(self, **kwargs):
            started.set()
            assert resume_read.wait(10)
            return query(self, **kwargs)

        monkeypatch.setattr(repo, "latest_terminal_activity", wait_for_detach)
        task = asyncio.create_task(_call(primary, LATEST))
        try:
            assert await asyncio.to_thread(started.wait, 10)
            primary.subscriptions["s"] = object()
        finally:
            resume_read.set()
        reply = await asyncio.wait_for(task, 10)
        assert reply["error"]["data"]["reason"] == "not_found"
        assert len(store.admissions.list(session_id="s", pending_only=False)) == 1