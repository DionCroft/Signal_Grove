"""Synthetic coordinator adapter for one trusted, worker-bound project action.

No RPC registration, policy files, grants or generic approval hooks are installed.
Only use with an isolated ledger and host callbacks. See the proof contract.
"""
from contextlib import closing, contextmanager
from dataclasses import asdict, dataclass, replace
from hashlib import sha256
from math import floor
from pathlib import Path
import re
from secrets import token_hex
import sqlite3
from threading import Lock
from time import monotonic, time
from unicodedata import category

from server_extensions.coordinator_workspaces.coordinator import (
    NativeReadContext, ReadRefused, _HEX, _ID, _identity, encode, scope_for,
)
from server_extensions.coordinator_workspaces.cron_run_once_approval import (
    MAX_REVIEWS, REVIEW_SECONDS, RunOnceScope,
)
from server_extensions.coordinator_workspaces.policy_file import open_owner_directory, read_owner_file
from server_extensions.coordinator_workspaces.reviewed_worker import OriginalWorkerReceipt, ProjectWorkerRoute
from server_extensions.worker_workspaces.approval_envelope import (
    ApprovalRefused, ReviewedWrite, _DEVICE, _INSTANCE, _PROJECT, _matches, sign,
)

_PROFILE = re.compile(r"[a-z0-9][a-z0-9_-]{0,63}")
_KEY = {"profile", "session_id", "admission_id", "authority_epoch", "execution_generation"}
_RECEIPT = _KEY | {"action_id"}
_DECIDE = _RECEIPT | {"review_digest", "choice"}


@dataclass(frozen=True, repr=False)
class Run:
    profile: str
    session_id: str
    admission_id: str
    authority_epoch: int
    execution_generation: int


@dataclass(frozen=True, repr=False)
class HostAction:
    """Immutable, private dispatcher registration. Never construct from RPC input."""
    action_id: str
    local_scope: RunOnceScope


@dataclass(frozen=True, repr=False)
class OwnerView:
    """Returned under the host's grant, session and live-action lock."""
    actor: NativeReadContext
    run: Run
    live_epoch: int
    host_owner: str
    subscribed: bool
    capabilities: frozenset[str]
    action: HostAction | None


@dataclass(frozen=True, repr=False)
class _Review:
    owner: OwnerView
    scope: RunOnceScope
    expires: float


def _parse(params, required):
    if type(params) is not dict or set(params) != required:
        raise ReadRefused("INVALID")
    run = Run(**{key: params[key] for key in _KEY})
    if (not _matches(_PROFILE, run.profile) or run.profile == "all"
            or not _identity(run.session_id) or len(run.session_id) > 256 or not run.session_id.strip()
            or not _matches(_ID, run.admission_id)
            or any(type(n) is not int or not 0 < n < 2**63
                   for n in (run.authority_epoch, run.execution_generation))
            or ("action_id" in required and not _matches(_ID, params["action_id"]))
            or ("choice" in required and (type(params["choice"]) is not str
                                          or not _matches(_HEX, params["review_digest"])
                                          or params["choice"] not in ("once", "deny")))):
        raise ReadRefused("INVALID")
    return run


def _digest(domain, fields):
    return sha256(b"project-action-proof-v1\0" + domain + b"\0" + encode(fields, maximum=256 * 1024)).hexdigest()


def initialize_fixture_ledger(path):
    """Explicit creation only on a brand-new synthetic test file."""
    path.touch(exist_ok=False)
    with closing(sqlite3.connect(path)) as db, db:
        db.execute("""CREATE TABLE decisions(
            execution TEXT PRIMARY KEY, binding TEXT NOT NULL, choice TEXT NOT NULL,
            worker TEXT, instance TEXT, project TEXT, packet_sha TEXT)""")


class ProjectActionReviews:
    """Only the holder of a committed one-time choice may submit a reviewed write.

    hold() is supplied by the authenticated host for each call. It must hold
    the exact live owner/session and local action grant through each block.
    The worker refresh callback is the equivalent of ReviewedWorkerSsh.refresh_scope.
    All external worker calls run outside the host lock.
    """
    def __init__(self, authority, routes, refresh, ledger, *, clock=monotonic, wall=time):
        if (not _identity(authority) or len(authority) > 256 or not callable(refresh)
                or type(routes) is not dict or not 1 <= len(routes) <= 8
                or any(not _matches(_DEVICE, name) or type(route) is not ProjectWorkerRoute
                       or not callable(route.submit) or not callable(route.observe)
                       for name, route in routes.items())):
            raise ReadRefused("INVALID")
        self.authority, self.routes, self.refresh = authority, dict(routes), refresh
        self._uri = Path(ledger).absolute().as_uri()
        self._clock, self._wall = clock, wall
        self._lock, self._reviews = Lock(), {}

    @contextmanager
    def _view(self, hold, run, expected=None, *, receipt=False):
        with hold() as view:
            if (type(view) is not OwnerView or type(view.actor) is not NativeReadContext
                    or type(view.run) is not Run or view.run != run
                    or view.host_owner != view.actor.subject or view.subscribed is not True
                    or type(view.live_epoch) is not int or view.live_epoch < run.authority_epoch
                    or (not receipt and view.live_epoch != run.authority_epoch)
                    or type(view.capabilities) is not frozenset
                    or not {"session:operator", "session:approve", "session:read"} <= view.capabilities
                    or not all(_identity(value) for value in asdict(view.actor).values())):
                raise ReadRefused("DENIED")
            if expected is not None:
                if view.actor != expected.actor or view.action is not expected.action:
                    raise ReadRefused("CHANGED")
            yield view

    def _scope_id(self, owner):
        return scope_for(self.authority, owner.actor.subject, owner.actor.profile_id)

    def _identity(self, owner, action_id):
        # Unique independent of the requested conversation, so rebinding an ID
        # to another session cannot create a second dispatch.
        execution = _digest(b"execution", [self.authority, action_id])[:32]
        binding = _digest(b"receipt", [self._scope_id(owner), asdict(owner.run), action_id])
        return execution, binding

    def _read(self, execution):
        try:
            with closing(sqlite3.connect(self._uri + "?mode=ro", uri=True, timeout=0)) as db:
                return db.execute("SELECT binding, choice, worker, instance, project, packet_sha "
                                  "FROM decisions WHERE execution=?", (execution,)).fetchone()
        except sqlite3.Error:
            raise ReadRefused("UNAVAILABLE") from None

    def _refresh(self, owner):
        local = owner.action.local_scope
        if (type(local) is not RunOnceScope or local.access != "write"
                or not _matches(_PROJECT, local.project) or not _matches(_INSTANCE, local.worker_instance)
                or not _matches(_DEVICE, local.worker) or local.worker not in self.routes):
            raise ReadRefused("DENIED")
        local.values()
        if (len(local.branch) > 1024 or any(not field.strip() or
                any(category(char) in ("Cc", "Cf") and char not in "\n\t" for char in field)
                for field in (local.workspace, local.branch, local.task))):
            raise ReadRefused("INVALID")
        try:
            observed = self.refresh(owner.actor, owner.run.profile, local)
        except Exception:
            raise ReadRefused("UNAVAILABLE") from None
        if (type(observed) is not RunOnceScope or observed.checkout_revision is None
                or observed.write_policy_revision is None
                or replace(local, checkout_revision=observed.checkout_revision,
                           write_policy_revision=observed.write_policy_revision) != observed
                or (local.checkout_revision is not None and local != observed)):
            raise ReadRefused("CHANGED")
        observed.values()
        return observed

    def current(self, params, hold):
        run = _parse(params, _KEY)
        empty = {**asdict(run), "status": "none"}
        with self._view(hold, run) as owner:
            if owner.action is None:
                return empty
            if type(owner.action) is not HostAction or not _matches(_ID, owner.action.action_id):
                raise ReadRefused("DENIED")
            action_id = owner.action.action_id
            execution, binding = self._identity(owner, action_id)
            if self._read(execution) is not None:
                return empty
        observed = self._refresh(owner)
        with self._view(hold, run, owner), self._lock:
            if self._read(execution) is not None:
                return empty
            now = self._clock()
            self._reviews = {d: r for d, r in self._reviews.items() if r.expires > now}
            for digest, review in self._reviews.items():
                if (review.owner.actor == owner.actor and review.owner.run == run
                        and review.owner.action is owner.action and review.scope == observed):
                    left = floor(review.expires - now)
                    if left > 0:
                        return self._payload(run, action_id, digest, left, observed)
            if len(self._reviews) >= MAX_REVIEWS:
                raise ReadRefused("BUSY")
            digest = _digest(b"review", [binding, observed.values(), token_hex(32)])
            self._reviews[digest] = _Review(owner, observed, now + REVIEW_SECONDS)
            return self._payload(run, action_id, digest, REVIEW_SECONDS, observed)

    @staticmethod
    def _payload(run, action_id, digest, ttl, scope):
        return {**asdict(run), "action_id": action_id, "status": "pending", "review_digest": digest,
                "choices": ["once", "deny"], "expires_in_seconds": ttl, "scope": scope.review_payload()}

    def _packet(self, review, execution, digest):
        owner, scope = review.owner, review.scope
        route = self.routes[scope.worker]
        with open_owner_directory(route.key_directory) as parent:
            key, _ = read_owner_file(parent, route.key_name, 32)
        seconds = floor(review.expires - self._clock())
        if seconds < 1:
            raise ReadRefused("EXPIRED")
        issued = floor(self._wall())
        packet = ReviewedWrite(
            authority=self.authority, scope_id=self._scope_id(owner), profile=owner.run.profile,
            project=scope.project, workspace=scope.workspace, branch=scope.branch, commit=scope.commit,
            worker=scope.worker, worker_instance=scope.worker_instance, checkout_revision=scope.checkout_revision,
            access="write", task=scope.task, execution_id=execution, review_digest=digest,
            write_policy_revision=scope.write_policy_revision, issued_at=issued, expires_at=issued + seconds,
        )
        try:
            return sign(packet, key)
        except ApprovalRefused:
            raise ReadRefused("DENIED") from None

    def decide(self, params, hold):
        run = _parse(params, _DECIDE)
        choice, digest, action_id = params["choice"], params["review_digest"], params["action_id"]
        with self._lock:
            review = self._reviews.get(digest)
        if review is None or review.expires <= self._clock():
            raise ReadRefused("EXPIRED")
        with self._view(hold, run, review.owner) as owner:
            if owner.run != review.owner.run or owner.action.action_id != action_id:
                raise ReadRefused("CHANGED")
            execution, binding = self._identity(owner, action_id)
            with self._lock:
                if self._reviews.pop(digest, None) is not review:
                    raise ReadRefused("EXPIRED")
        selector = (None,) * 4
        if choice == "once":
            scope = self._refresh(owner)
            if scope != review.scope:
                raise ReadRefused("CHANGED")
            packet = self._packet(review, execution, digest)
            selector = (scope.worker, scope.worker_instance, scope.project, sha256(packet).hexdigest())
        # No reauthorization or submission on an ambiguous commit, even after
        # restart. The receipt path has observation authority only.
        try:
            with self._view(hold, run, owner):
                with closing(sqlite3.connect(self._uri + "?mode=rw", uri=True, timeout=0)) as db, db:
                    db.execute("BEGIN IMMEDIATE")
                    if self._clock() >= review.expires:
                        raise ReadRefused("EXPIRED")
                    db.execute("INSERT INTO decisions VALUES (?,?,?,?,?,?,?)",
                               (execution, binding, choice, *selector))
        except sqlite3.IntegrityError:
            raise ReadRefused("DUPLICATE", request_submitted=True) from None
        except sqlite3.Error:
            raise ReadRefused("UNAVAILABLE", request_submitted=True) from None
        if choice == "once" and self._clock() < review.expires:
            try:
                self.routes[scope.worker].submit(packet)
            except Exception:
                pass  # Delivery may have committed. Never submit a second time.
        return self.receipt({**asdict(run), "action_id": action_id}, hold)

    def receipt(self, params, hold):
        run = _parse(params, _RECEIPT)
        action_id = params["action_id"]
        result = {**asdict(run), "action_id": action_id, "status": "unknown", "decision": None,
                  "execution": "unknown", "execution_id": None}
        with self._view(hold, run, receipt=True) as owner:
            execution, binding = self._identity(owner, action_id)
            try:
                row = self._read(execution)
            except ReadRefused:
                return result
            if row is None or row[0] != binding:
                return result
            _, choice, worker, instance, project, digest = row
            if choice == "deny" and row[2:] == (None,) * 4:
                return {**result, "status": "confirmed", "decision": "deny", "execution": "not_started"}
            if (choice != "once" or not _matches(_DEVICE, worker) or not _matches(_INSTANCE, instance)
                    or not _matches(_PROJECT, project) or not _matches(_HEX, digest)):
                return result
            result.update(status="confirmed", decision="once", execution_id=execution)
            selector = OriginalWorkerReceipt(execution, self._scope_id(owner), run.profile, project,
                                             worker, instance, digest)
        try:
            observed = self.routes[worker].observe(selector)
        except Exception:
            observed = None
        with self._view(hold, run, receipt=True) as current:
            if current.actor != owner.actor:
                raise ReadRefused("DENIED")
            if (type(observed) is dict and set(observed) == {"id", "state", "approval_sha256"}
                    and observed["id"] == execution and observed["approval_sha256"] == digest
                    and observed["state"] in ("completed", "failed")):
                result["execution"] = observed["state"]
        return result
