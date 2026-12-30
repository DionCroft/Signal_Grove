"""Opt-in, single-run writer for the disposable Hermes gateway. No client identity in RPC data."""
import json
from time import monotonic_ns

from .review_inbox import append, control, current_review, latest, leased, now_ms, submit, transaction


DURATION_NS = 12_000_000_000
_SCOPE = {"session_id", "profile", "run_id", "operation"}


def create_controller(db):
    db.executescript("""
        CREATE TABLE controller (
            slot INTEGER PRIMARY KEY CHECK(slot = 1), generation INTEGER NOT NULL,
            deadline_ns INTEGER, sealed_review TEXT, instance INTEGER NOT NULL
        );
        INSERT INTO controller VALUES(1, 0, NULL, NULL, 0);
    """)


def handoff_state(db, review_id):
    """Only an exact, sealed review can cross the process boundary in a leased trial."""
    if not leased(db):
        return "ready"
    row = db.execute("SELECT deadline_ns, sealed_review FROM controller WHERE slot=1").fetchone()
    if not row or type(row[0]) is not int or monotonic_ns() >= row[0]:
        return "refused"
    if row[1] is None:
        return "waiting"
    return "ready" if row[1] == review_id else "refused"


def _connected(socket):
    return socket is not None and getattr(socket, "closed", True) is False


def _reply(status, generation=None):
    result = {"version": 1, "status": status}
    if generation is not None:
        result["generation"] = generation
    return result


class ControllerLease:
    """SQLite serializes lease changes, controls and choices with the host Save gate.

    Only one fixture run exists in this database. Its socket object never leaves the
    plugin worker. A new plugin instance cannot inherit an old socket's authority.
    """
    def __init__(self, path):
        self.path = path
        self._holder = None
        # Fence late workers from a plugin instance that predates a reload.
        with transaction(path, write=True) as db:
            db.execute("UPDATE controller SET instance=instance+1 WHERE slot=1")
            self._instance, = db.execute("SELECT instance FROM controller WHERE slot=1").fetchone()

    def _retire(self, db, step):
        if step["kind"] == "review":
            # A pending Allow is local to the old controller. Keep an explicit denial final.
            db.execute("DELETE FROM review")
            append(db, "paused")
        db.execute("UPDATE controller SET generation=generation+1, deadline_ns=NULL WHERE slot=1")
        self._holder = None

    def _state(self, db, caller):
        generation, deadline, sealed, instance = db.execute(
            "SELECT generation, deadline_ns, sealed_review, instance FROM controller WHERE slot=1").fetchone()
        if instance != self._instance:
            return "closed", generation
        step = latest(db)
        if sealed is not None or not step or step["kind"] not in ("review", "paused", "resuming"):
            return "closed", generation
        if step["kind"] == "review":
            row = db.execute("SELECT expires_ms, choice FROM review").fetchone()
            if not row or row[1] == "deny" or now_ms() >= row[0]:
                return "closed", generation
        if deadline is not None:
            if monotonic_ns() < deadline and _connected(self._holder):
                return ("held" if self._holder is caller else "busy"), generation
            if step["kind"] not in ("review", "paused"):
                return "closed", generation
            self._retire(db, step)
            generation += 1
        return ("available" if step["kind"] in ("review", "paused") else "closed"), generation

    def _sealed_stop(self, db, caller, generation, *, replay=False):
        if caller is not self._holder or not _connected(caller):
            return False
        row = db.execute("SELECT generation, deadline_ns, instance FROM controller "
                         "WHERE slot=1 AND sealed_review IS NOT NULL").fetchone()
        if not row or row[0] != generation or row[2] != self._instance or monotonic_ns() >= row[1]:
            return False
        step = latest(db)
        return step["kind"] in ("review", "saving") or replay and step["kind"] in ("stopping", "reconciling")

    def request(self, params, *, session_id, caller=None):
        if (not _connected(caller) or type(params) is not dict or not session_id
                or params.get("session_id") != session_id or params.get("profile") != "default"
                or type(params.get("run_id")) is not str):
            return _reply("invalid")
        op = params.get("operation")
        keys = _SCOPE if op == "status" else _SCOPE | {"generation", "sequence"}
        if op == "seal":
            keys = keys | {"review_id"}
            if type(params.get("review_id")) is not str:
                return _reply("invalid")
        if (op not in ("status", "acquire", "release", "seal") or params.keys() != keys
                or op != "status" and (type(params["generation"]) is not int or type(params["sequence"]) is not int)):
            return _reply("invalid")
        with transaction(self.path, write=True) as db:
            if not db.execute("SELECT 1 FROM run WHERE session_id=? AND run_id=?",
                              (session_id, params["run_id"])).fetchone():
                return _reply("changed")
            state, generation = self._state(db, caller)
            if op == "status" and state == "closed" and self._sealed_stop(db, caller, generation):
                return dict(_reply(state, generation), stop_only=True)
            if op == "status" or state == "closed":
                return _reply(state, generation)
            step = latest(db)
            if (params["generation"] != generation or params["sequence"] != step["sequence"]
                    or not _connected(caller)):
                return _reply("changed", generation)
            if op == "acquire":
                if state != "available":
                    return _reply(state, generation)
                db.execute("UPDATE controller SET generation=generation+1, deadline_ns=? WHERE slot=1",
                           (monotonic_ns() + DURATION_NS,))
                self._holder = caller
                return _reply("held", generation + 1)
            if state != "held" or step["kind"] not in ("review", "paused"):
                return _reply("changed", generation)
            if op == "release":
                self._retire(db, step)
                return _reply("released", generation + 1)
            row = db.execute("SELECT body, expires_ms, choice FROM review").fetchone()
            if not row or row[2] != "allow_once" or row[1] <= now_ms():
                return _reply("changed", generation)
            offer = json.loads(row[0])
            if params["review_id"] != offer["id"] or not current_review(step, offer):
                return _reply("changed", generation)
            # A completed handoff is no longer transferable. The host still independently
            # checks the deadline, offer, site version and intended order before dispatch.
            db.execute("UPDATE controller SET sealed_review=? WHERE slot=1", (offer["id"],))
            # Only this socket can still ask to stop. The decision cannot be reopened.
            return _reply("sealed", generation)

    def _write(self, operation, params, session_id, caller):
        if not _connected(caller) or type(params) is not dict or type(params.get("generation")) is not int:
            return _reply("invalid")
        body = dict(params)
        generation = body.pop("generation")

        def guard(db):
            if not _connected(caller):
                return False
            if operation is control and body.get("command") == "stop" and self._sealed_stop(
                    db, caller, generation, replay=True):
                return True
            return self._state(db, caller) == ("held", generation)

        return operation(self.path, session_id, body, guard=guard)

    def control(self, params, *, session_id, caller=None):
        return self._write(control, params, session_id, caller)

    def decide(self, params, *, session_id, caller=None):
        return self._write(submit, params, session_id, caller)
