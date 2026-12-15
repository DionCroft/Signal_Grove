"""Synthetic project action proof. No native installation, grant, network or subprocess."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing, contextmanager, nullcontext
from dataclasses import asdict, replace
import json
import os
import sqlite3
from threading import Barrier, RLock, local
from time import time

import pytest

from scripts.native import project_action_review as proof
from server_extensions.coordinator_workspaces.reviewed_ssh import ReviewedWorkerSsh
from server_extensions.worker_workspaces import reviewed_dispatch as gates, reviewed_operator as broker
from server_extensions.worker_workspaces.approval_envelope import _json, verify
from server_extensions.worker_workspaces.reviewed_checkout import ReviewedCheckout
from server_extensions.worker_workspaces.workspace_provider import RegisteredProject, WorkspaceError, WorkspaceProvider


AUTHORITY = "synthetic-host"
PROJECT, WORKER, PROFILE = "synthetic-project", "WORKER-A", "default"
TASK = "Record one synthetic test marker."
SID = "S-1-5-21-123-456-789-1000"
INSTANCE = "08aae96d-eaf9-4c66-9743-211144f629ee"
RUN = proof.Run(PROFILE, "fixture-session", "1" * 32, 7, 3)
KEY = asdict(RUN)
ACTION = "2" * 32
RECEIPT = {**KEY, "action_id": ACTION}


def choose(review, choice="once"):
    return {**RECEIPT, "review_digest": review["review_digest"], "choice": choice}


class LocalChannel(ReviewedWorkerSsh):
    """Reuse the existing wire validators, replacing every transport with a local call."""
    def __init__(self, case):
        self.case, self._authority, self._worker = case, AUTHORITY, WORKER

    def _call(self, operation, scope, profile, project, *, expected=None, **fields):
        c = self.case
        assert not getattr(c.thread_state, "holding", False)
        c.calls.append(operation)
        if operation == "reviewed_prepare":
            result = asdict(c.worker.prepare(scope, profile, project))
            c.after_prepare()
            return result["worker_instance"], result
        if operation == "reviewed_submit":
            c.packet = _json(fields["approval"])
            if c.delivery == "lost_before_accept":
                raise TimeoutError
            if c.delivery == "changed_before_accept":
                c.change_checkout()
            response = c.worker.accept(c.packet, expected_route=(scope, profile, project, expected),
                                       approval_sha256=fields["approval_sha256"])
            c.accepted.append(response)
            if c.delivery == "complete":
                c.claim()
                c.launch()
                raise TimeoutError("Synthetic worker acknowledgment lost after completion")
            return expected, response
        if operation == "reviewed_observe":
            result = c.new_worker().observe(scope, profile, project, fields["execution_id"],
                                           fields["receipt_worker_instance"],
                                           approval_sha256=fields["approval_sha256"])
            c.after_observe()
            return INSTANCE, c.observation(result)
        raise AssertionError(operation)


class Case:
    def __init__(self, tmp_path, monkeypatch):
        self.db, self.queue_path = tmp_path / "fixture-decisions.sqlite", tmp_path / "fixture-queue.sqlite"
        proof.initialize_fixture_ledger(self.db)
        self.key = os.urandom(32)
        self.lock, self.thread_state = RLock(), local()
        self.calls, self.accepted, self.effects = [], [], []
        self.after_prepare = self.after_observe = lambda: None
        self.observation = lambda r: r
        self.delivery, self.clock = "complete", 10.0
        self.actor = proof.NativeReadContext("fixture-owner", "fixture-home", "transport", "runtime")
        self.live_epoch, self.host_owner, self.subscribed = RUN.authority_epoch, self.actor.subject, True
        self.scope_id = proof.scope_for(AUTHORITY, self.actor.subject, self.actor.profile_id)
        self.run = RUN
        self.capabilities = frozenset({"session:approve", "session:operator", "session:read"})
        self.scope = proof.RunOnceScope(PROJECT, str(tmp_path), "fixture/review", WORKER, INSTANCE,
                                        "write", "a" * 64, TASK, "b" * 40)
        self.action = proof.HostAction(ACTION, self.scope)
        self.registration = RegisteredProject(PROJECT, WORKER, str(tmp_path), "c" * 64, self.scope_id)
        self.checkout = ReviewedCheckout(self.registration, INSTANCE, str(tmp_path), (1, 2), (3, 4),
                                         self.scope.branch, self.scope.commit)
        self.provider = WorkspaceProvider(lambda *a: self.registration, scope_id=self.scope_id)
        self.provider.device, self.provider.instance = WORKER, INSTANCE
        self.owner = broker.OwnerObservation(WORKER, SID, 1234, 100, 1, True)
        self.policy = {"schema": 1, "authority": AUTHORITY, "device": WORKER, "owner_sid": SID,
                       "grants": [{"scope_id": self.scope_id, "profile": PROFILE, "project": PROJECT,
                                   "model_profile": "fixture", "native_scope": "d" * 64 + ":fixture"}]}

        def credentials(path, *, owner_sid, maximum):
            assert owner_sid == SID and path in ("fixture-policy", "fixture-key")
            data = self.key if path == "fixture-key" else json.dumps(self.policy).encode()
            assert len(data) <= maximum
            return data

        def observe(provider, project, *, git_executable):
            assert provider is self.provider and project == PROJECT and git_executable == "fixture-git"
            return self.checkout

        def hold_checkout(provider, expected, *, git_executable):
            if observe(provider, PROJECT, git_executable=git_executable) != expected:
                raise WorkspaceError("CHANGED")
            return nullcontext(expected)

        monkeypatch.setattr(proof, "open_owner_directory", lambda directory: nullcontext(directory))
        monkeypatch.setattr(proof, "read_owner_file", lambda *args: (self.key, None))
        monkeypatch.setattr(broker, "read_protected_file", credentials)
        monkeypatch.setattr(broker, "observe_checkout", observe)
        for module in (broker, gates):
            monkeypatch.setattr(module, "hold_reviewed_checkout", hold_checkout)
        self.worker = self.new_worker()
        self.channel = LocalChannel(self)
        self.routes = {WORKER: proof.ProjectWorkerRoute(tmp_path, "fixture-key", self.channel.submit,
                                                       self.channel.observe)}
        self.service = self.reconnect()

    @contextmanager
    def hold(self):
        with self.lock:
            self.thread_state.holding = True
            try:
                yield proof.OwnerView(self.actor, self.run, self.live_epoch, self.host_owner, self.subscribed,
                                      self.capabilities, self.action)
            finally:
                self.thread_state.holding = False

    @contextmanager
    def queue(self):
        with closing(sqlite3.connect(self.queue_path)) as db, db:
            db.execute("CREATE TABLE IF NOT EXISTS requests("
                       "id TEXT PRIMARY KEY,payload TEXT,state TEXT,created REAL,lease REAL)")
            yield db

    @contextmanager
    def read(self):
        with closing(sqlite3.connect(self.queue_path.as_uri() + "?mode=ro", uri=True)) as db:
            yield db

    def new_worker(self):
        return broker.ReviewedWorkerOperator(policy_path="fixture-policy", key_path="fixture-key",
                 provider_for_scope=lambda scope: self.provider if scope == self.scope_id else None,
                 queue_db=self.queue, read_queue=self.read, git_executable="fixture-git",
                 owner_observer=lambda: self.owner)

    def reconnect(self):
        return proof.ProjectActionReviews(AUTHORITY, self.routes, self.channel.refresh_scope, self.db,
                                          clock=lambda: self.clock)

    def change_checkout(self):
        self.checkout = replace(self.checkout, git_identity=(3, 6))

    def claim(self, *, mutate=False):
        self.ident = self.accepted[0]["id"]
        self.gate = self.worker.lookup(self.ident)
        with self.queue() as db:
            data, state = db.execute("SELECT payload, state FROM requests WHERE id=?", (self.ident,)).fetchone()
            self.data = json.loads(data)
            assert state == "ready"
            with self.gate.claim({**self.data, "prompt": "changed"} if mutate else self.data):
                assert db.execute("UPDATE requests SET state='claimed' WHERE id=? AND state='ready'",
                                  (self.ident,)).rowcount == 1

    def launch(self, *, mutate=False):
        with self.gate.launch({**self.data, "action": "start"} if mutate else self.data) as checkout:
            assert checkout == self.checkout
            assert self.data["prompt"] == TASK and self.data["action"] == "reviewed_start"
            assert self.data["binding"] == {"id": PROJECT, "device": WORKER, "root": self.scope.workspace}
            self.effects.append(self.ident)  # Sole synthetic execution effect.
        with self.queue() as db:
            assert db.execute("UPDATE requests SET state='completed' WHERE id=? AND state='claimed'",
                              (self.ident,)).rowcount == 1

    def review(self):
        return self.service.current(KEY, self.hold)


@pytest.fixture
def case(tmp_path, monkeypatch):
    return Case(tmp_path, monkeypatch)


@pytest.mark.parametrize("choice", ["once", "deny"])
def test_exact_scope_lost_ack_restart_without_replay(case, choice):
    review = case.review()
    assert review == {**KEY, "status": "pending", "action_id": ACTION, "scope": case.scope.review_payload(),
                      "choices": ["once", "deny"], "expires_in_seconds": 180, "review_digest": review["review_digest"]}
    assert len(review["review_digest"]) == 64
    assert case.review() == review
    with pytest.raises(TimeoutError):
        case.service.decide(choose(review, choice), case.hold)
        raise TimeoutError("Synthetic phone dropped its reply")
    assert case.review() == {**KEY, "status": "none"}
    case.actor = replace(case.actor, transport_id="reconnected")
    case.action = None
    new = case.reconnect()
    proof_row = new.receipt(RECEIPT, case.hold)
    assert proof_row == {**RECEIPT, "status": "confirmed", "decision": choice,
                         "execution": "completed" if choice == "once" else "not_started",
                         "execution_id": case.ident if choice == "once" else None}
    assert new.receipt(RECEIPT, case.hold) == proof_row
    assert TASK.encode() not in case.db.read_bytes()
    assert case.key not in case.db.read_bytes()
    with pytest.raises(proof.ReadRefused):
        new.decide(choose(review), case.hold)
    if choice == "deny":
        assert not case.queue_path.exists() and not case.effects
        assert set(case.calls) == {"reviewed_prepare"}
        return
    packet = verify(case.packet, case.key, now=time())
    assert (packet.task, packet.workspace, packet.worker, packet.project, packet.review_digest) == (
        TASK, case.scope.workspace, WORKER, PROJECT, review["review_digest"])
    assert case.effects == [packet.execution_id] and case.calls.count("reviewed_submit") == 1
    assert case.new_worker().accept(case.packet) == {"id": case.ident, "state": "completed"}
    with pytest.raises(WorkspaceError):
        case.launch()
    assert case.effects == [case.ident]


@pytest.mark.parametrize("change", ["action", "registration", "checkout", "worker", "worker-instance", "grant",
                                    "workspace", "branch", "commit", "policy", "transport", "revoked", "expiry"])
def test_stale_or_changed_review_never_submits(case, change):
    params = choose(case.review())
    if change == "checkout":
        case.change_checkout()
    elif change == "worker-instance":
        case.checkout = replace(case.checkout, worker_instance="0" + "1" * 7 + INSTANCE[8:])
    elif change == "grant":
        case.policy["grants"].clear()
    elif change == "policy":
        case.policy["grants"][0]["model_profile"] = "other"
    elif change == "transport":
        case.actor = replace(case.actor, transport_id="other")
    elif change == "revoked":
        case.action = None
    elif change == "expiry":
        case.clock += 180
    elif change == "registration":
        case.action = replace(case.action)  # Same fields and ID, different host waiter.
    else:
        delta = {"action": {"task": "different"}, "worker": {"worker": "WORKER-B"},
                 "workspace": {"workspace": "other"}, "branch": {"branch": "other"}, "commit": {"commit": "d" * 40}}
        case.action = replace(case.action, local_scope=replace(case.scope, **delta[change]))
    with pytest.raises(proof.ReadRefused):
        case.service.decide(params, case.hold)
    assert "reviewed_submit" not in case.calls and not case.effects
    assert case.service.receipt(RECEIPT, case.hold)["status"] == "unknown"


@pytest.mark.parametrize("phase", ["claim", "launch"])
@pytest.mark.parametrize("change", ["checkout", "worker", "action", "grant"])
def test_claim_and_launch_independently_recheck_and_spend(case, phase, change):
    case.delivery = "queued"
    row = case.service.decide(choose(case.review()), case.hold)
    assert row["decision"] == "once" and row["execution"] == "unknown"
    if phase == "launch":
        case.claim()
    old = case.checkout, case.owner, case.policy["grants"]
    if change == "checkout":
        case.change_checkout()
    elif change == "worker":
        case.owner = replace(case.owner, device="WORKER-B")
    elif change == "grant":
        case.policy["grants"] = []
    transition = getattr(case, phase)
    with pytest.raises(WorkspaceError):
        transition(mutate=change == "action")
    case.checkout, case.owner, case.policy["grants"] = old
    with pytest.raises(WorkspaceError):
        transition()
    assert not case.effects and case.reconnect().receipt(RECEIPT, case.hold) == row


@pytest.mark.parametrize("mode", ["lost_before_accept", "changed_before_accept"])
def test_ambiguous_or_stale_handoff_never_replayed(case, mode):
    case.delivery = mode
    review = case.review()
    row = case.service.decide(choose(review), case.hold)
    assert row["status"] == "confirmed" and row["decision"] == "once"
    assert row["execution"] == "unknown" and len(row["execution_id"]) == 32
    assert case.reconnect().receipt(RECEIPT, case.hold) == row
    assert case.reconnect().current(KEY, case.hold)["status"] == "none"
    assert case.calls.count("reviewed_submit") == 1 and not case.accepted and not case.effects


def test_foreign_and_incomplete_receipts_do_not_settle(case):
    row = case.service.decide(choose(case.review()), case.hold)
    assert row["execution"] == "completed"
    for observation in (lambda r: {**r, "approval_sha256": "0" * 64}, lambda r: {**r, "id": "0" * 32},
                        lambda r: {"id": r["id"], "state": "completed"}, lambda r: {**r, "state": "claimed"}):
        case.observation = observation
        assert case.reconnect().receipt(RECEIPT, case.hold) == {**row, "execution": "unknown"}
    case.observation = lambda r: r
    case.policy["grants"].clear()
    assert case.reconnect().receipt(RECEIPT, case.hold) == {**row, "execution": "unknown"}
    assert case.calls.count("reviewed_submit") == len(case.effects) == 1


@pytest.mark.parametrize("delta", [{"scope": {}}, {"worker": "WORKER-B"}, {"task": "different"},
                                   {"prompt_id": ACTION}, {"choice": "always"}, {"choice": "session"},
                                   {"execution_generation": True}, {"review_digest": "e" * 64},
                                   {"action_id": "a" * 32}, {"session_id": "other"}])
def test_client_cannot_supply_provenance_or_legacy_decision(case, delta):
    with pytest.raises(proof.ReadRefused):
        case.service.decide({**choose(case.review()), **delta}, case.hold)
    assert "reviewed_submit" not in case.calls


def test_recheck_after_awaiting_worker_observation(case):
    params = choose(case.review())
    def revoke():
        case.action = None
    case.after_prepare = revoke
    with pytest.raises(proof.ReadRefused):
        case.service.decide(params, case.hold)
    assert "reviewed_submit" not in case.calls


def test_authorization_and_receipt_selector(case):
    approved = case.service.decide(choose(case.review()), case.hold)
    assert approved["execution"] == "completed"
    original = case.actor
    for other in (replace(original, subject="other"), replace(original, profile_id="other")):
        case.actor = other
        case.host_owner = other.subject
        assert case.service.receipt(RECEIPT, case.hold)["status"] == "unknown"
    case.actor = original
    case.live_epoch += 1
    for change in ({"session_id": "other"}, {"profile": "other"}, {"authority_epoch": 8},
                   {"execution_generation": 4}, {"admission_id": "f" * 32}):
        case.run = replace(RUN, **change)
        assert case.service.receipt({**RECEIPT, **change}, case.hold)["status"] == "unknown"
    case.run = RUN
    case.live_epoch = RUN.authority_epoch
    def revoke():
        case.capabilities = case.capabilities - {"session:approve"}
    case.after_observe = revoke
    with pytest.raises(proof.ReadRefused):
        case.service.receipt(RECEIPT, case.hold)
    with pytest.raises(proof.ReadRefused):
        case.review()
    assert case.effects == [approved["execution_id"]]


@pytest.mark.parametrize("first", ["deny", "once"])
def test_first_committed_choice_survives_other_prepared_review(case, first):
    other = case.reconnect()
    old = other.current(KEY, case.hold)
    choice = case.service.decide(choose(case.review(), first), case.hold)
    with pytest.raises(proof.ReadRefused):
        other.decide(choose(old, "once" if first == "deny" else "deny"), case.hold)
    assert other.receipt(RECEIPT, case.hold) == choice
    assert case.calls.count("reviewed_submit") == int(first == "once")


def test_concurrent_answers_single_durable_winner(case):
    services = [case.reconnect() for _ in range(2)]
    decisions = [choose(service.current(KEY, case.hold)) for service in services]
    ready = Barrier(2)
    case.after_prepare = lambda: ready.wait(timeout=5)
    def answer(i):
        try:
            return services[i].decide(decisions[i], case.hold)
        except proof.ReadRefused:
            return None
    with ThreadPoolExecutor(max_workers=2) as pool:
        rows = list(pool.map(answer, (0, 1)))
    assert sum(row is not None for row in rows) == 1
    assert len(case.accepted) == len(case.effects) == case.calls.count("reviewed_submit") == 1
    assert case.reconnect().receipt(RECEIPT, case.hold)["execution"] == "completed"


def test_current_decision_requires_live_epoch_old_receipt_is_readable(case):
    old = choose(case.review())
    other = case.reconnect()
    receipt = other.decide(choose(other.current(KEY, case.hold)), case.hold)
    case.live_epoch += 1
    with pytest.raises(proof.ReadRefused):
        case.service.decide(old, case.hold)
    with pytest.raises(proof.ReadRefused):
        case.review()
    case.actor = replace(case.actor, authority_instance="after-restart", transport_id="new")
    assert case.reconnect().receipt(RECEIPT, case.hold) == receipt
    case.live_epoch = RUN.authority_epoch - 1
    with pytest.raises(proof.ReadRefused):
        other.receipt(RECEIPT, case.hold)
    assert len(case.effects) == 1


@pytest.mark.parametrize("attribute,value", [("host_owner", "other"), ("subscribed", False),
                                             ("capabilities", frozenset({"session:approve"}))])
def test_authentication_lost_before_deciding(case, attribute, value):
    request = choose(case.review())
    setattr(case, attribute, value)
    with pytest.raises(proof.ReadRefused):
        case.service.decide(request, case.hold)
    with pytest.raises(proof.ReadRefused):
        case.service.receipt(RECEIPT, case.hold)
    assert "reviewed_submit" not in case.calls


def test_uncommitted_choice_does_not_dispatch_or_confirm(case):
    request = choose(case.review())
    with closing(sqlite3.connect(case.db)) as holder:
        holder.execute("BEGIN IMMEDIATE")
        with pytest.raises(proof.ReadRefused) as failure:
            case.service.decide(request, case.hold)
        assert failure.value.request_submitted is True
    assert "reviewed_submit" not in case.calls and not case.effects
    assert case.reconnect().receipt(RECEIPT, case.hold) == {
        **RECEIPT, "status": "unknown", "decision": None, "execution": "unknown", "execution_id": None}
    with pytest.raises(proof.ReadRefused):
        case.service.decide(request, case.hold)


def test_held_or_failed_worker_separate_from_decision(case):
    case.delivery = "queued"
    receipt = case.service.decide(choose(case.review()), case.hold)
    assert receipt["decision"] == "once" and receipt["execution"] == "unknown"
    with case.queue() as db:
        db.execute("UPDATE requests SET state='failed' WHERE id=?", (receipt["execution_id"],))
    assert case.reconnect().receipt(RECEIPT, case.hold) == {**receipt, "execution": "failed"}
    assert not case.effects


def test_action_text_is_private_and_review_token_cannot_be_refreshed_by_replay(case):
    review = case.review()
    old = case.checkout
    case.change_checkout()
    with pytest.raises(proof.ReadRefused):
        case.service.decide(choose(review), case.hold)
    case.checkout = old
    with pytest.raises(proof.ReadRefused):
        case.service.decide(choose(review), case.hold)
    assert case.review()["review_digest"] != review["review_digest"]
    case.action = replace(case.action, local_scope=replace(case.scope, task="misleading\u202etext"))
    with pytest.raises(proof.ReadRefused):
        case.review()
    assert "reviewed_submit" not in case.calls


def test_denied_action_has_no_unsigned_worker_admission(case):
    review = case.review()
    result = case.service.decide(choose(review, "deny"), case.hold)
    assert result["decision"] == "deny"
    forged = {**review, "action": "reviewed_start", "choice": "once"}
    with pytest.raises(WorkspaceError):
        case.worker.accept(_json(forged))
    with pytest.raises(WorkspaceError):
        case.worker.lookup(ACTION)
    assert not case.queue_path.exists() and not case.effects


def test_stale_action_after_coordinator_restart_is_inert(case):
    stale = choose(case.review())
    new = case.reconnect()
    with pytest.raises(proof.ReadRefused):
        new.decide(stale, case.hold)
    assert new.current(KEY, case.hold)["review_digest"] != stale["review_digest"]
    assert new.receipt(RECEIPT, case.hold)["status"] == "unknown"
    assert "reviewed_submit" not in case.calls
