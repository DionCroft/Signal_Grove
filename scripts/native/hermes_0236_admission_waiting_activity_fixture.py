"""Verify discovery of an exact owner receipt before the gateway claims it."""
import asyncio
from dataclasses import asdict
from threading import Event

import pytest

from gateway.session_authority import LiveSession
from tests.fixtures.storage_holder import raw_holder
from tests.fixtures.storage_seed import seed_session
from tests.gateway.test_prompt_queued_controls import _call, _connection
from tests.gateway.test_session_authority_cancel_settlement import REF, _authority
from hermes_0236_admission_latest_activity_fixture import discovery as latest_discovery, enqueue, peer


WAITING = "prompt.activity.waiting"


async def waiting(link, **fields):
    envelope = await _call(link, WAITING, **fields)
    assert "error" not in envelope, envelope
    assert set(envelope["result"]) == {"receipt"}
    return envelope["result"]["receipt"]


@pytest.mark.asyncio
async def test_waiting_selects_earliest_owned_visible_journaled_request(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    owner = _connection(authority)
    second = peer(authority)
    foreign = peer(authority, "other-principal")
    monkeypatch.setattr(authority, "_schedule", lambda ref: None)
    with store:
        assert await waiting(second) is None
        foreign_queued = await enqueue(authority, foreign, "unrelated-owner")
        hidden = await enqueue(authority, owner, "hidden", hidden=True)
        unjournaled = await enqueue(authority, owner, "legacy")
        first = await enqueue(authority, owner, "oldest-visible")
        second_queued = await enqueue(authority, owner, "newest-visible")

        def remove_journal(conn):
            conn.execute("DELETE FROM session_admission_activity WHERE admission_id=?", (unjournaled.admission_id,))
        raw_holder(store)._execute_write(remove_journal)

        assert foreign_queued.sequence < hidden.sequence < unjournaled.sequence < first.sequence < second_queued.sequence
        durable_before = store.admissions.list(session_id="s", pending_only=False)
        picked = await waiting(second)
        assert picked == asdict(first)
        assert set(picked) == {
            "admission_id", "ref", "sequence", "status", "outcome", "authority_epoch", "execution_generation",
        }
        assert picked["status"] == "queued" and picked["execution_generation"] is None
        assert await waiting(second) == picked
        assert await waiting(foreign) == asdict(foreign_queued)
        assert await latest_discovery(second) is None

        seed_session(store, "another-chat", "test")
        authority.sessions["another-chat"] = LiveSession(authority.sessions["s"].source, "other-route")
        second.subscriptions["another-chat"] = object()
        assert await waiting(second, session_id="another-chat") is None
        assert store.admissions.list(session_id="s", pending_only=False) == durable_before

        terminal = await authority.cancel_queued(owner.actor, REF, first.admission_id)
        assert await latest_discovery(second) == asdict(terminal)
        assert await waiting(second) == asdict(second_queued)
        assert len(store.admissions.list(session_id="s", pending_only=False)) == 5


@pytest.mark.asyncio
async def test_waiting_rejects_profile_override_and_unattached_reads(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    from gateway import session_local_adoption

    owner = peer(authority)
    unattached = peer(authority, attached=False)
    read_only = peer(authority, capabilities=["session:read"])

    def refuse_side_effect(*args):
        raise AssertionError("Unexpected adoption or profile routing from an attached-only read")

    monkeypatch.setattr(type(owner), "_sibling_for", refuse_side_effect)
    monkeypatch.setattr(session_local_adoption, "adopt_before_restore", refuse_side_effect)
    with store:
        for connection, fields, reason in (
            (unattached, {}, "not_found"),
            (owner, {"session_id": "other-chat"}, "not_found"),
            (owner, {"session_id": ""}, "invalid_params"),
            (owner, {"session_id": 7}, "invalid_params"),
            (owner, {"profile": "another-home"}, "invalid_params"),
            (owner, {"admission_id": "other"}, "invalid_params"),
            (owner, {"include_result": True}, "invalid_params"),
            (read_only, {}, "permission_denied"),
        ):
            result = await _call(connection, WAITING, **fields)
            assert result["error"]["data"]["reason"] == reason, result


@pytest.mark.asyncio
async def test_waiting_discards_read_after_attachment_changes(tmp_path, monkeypatch):
    store, authority = _authority(tmp_path, monkeypatch)
    owner = _connection(authority)
    monkeypatch.setattr(authority, "_schedule", lambda ref: None)
    entered = Event()
    finish = Event()
    repo = type(store.admissions)
    original = repo.waiting_activity

    def hold_read(self, **params):
        entered.set()
        assert finish.wait(10)
        return original(self, **params)

    monkeypatch.setattr(repo, "waiting_activity", hold_read)
    with store:
        await enqueue(authority, owner, "pending-before-detach")
        reader = asyncio.create_task(_call(owner, WAITING))
        try:
            assert await asyncio.to_thread(entered.wait, 10)
            owner.subscriptions["s"] = object()
        finally:
            finish.set()
        assert (await asyncio.wait_for(reader, 10))["error"]["data"]["reason"] == "not_found"
        assert len(store.admissions.list(session_id="s", pending_only=False)) == 1
