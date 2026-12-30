"""The authenticated lab's one-use decision inbox. Only the order controller grants Save."""
from contextlib import closing, contextmanager
import json
import sqlite3
from time import time_ns


def now_ms():
    return time_ns() // 1_000_000


def canonical(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), allow_nan=False)


@contextmanager
def transaction(path, *, write=False):
    mode = "rw" if write else "ro"
    with closing(sqlite3.connect(f"{path.as_uri()}?mode={mode}", uri=True)) as connection, connection:
        connection.execute("BEGIN IMMEDIATE" if write else "BEGIN")
        yield connection


def latest(db):
    row = db.execute("SELECT body FROM event ORDER BY sequence DESC LIMIT 1").fetchone()
    return json.loads(row[0]) if row else None


def append(db, kind, **fields):
    previous = latest(db)
    sequence = previous["sequence"] + 1 if previous else 1
    event = {"sequence": sequence, "at_ms": now_ms(), "kind": kind, **fields}
    db.execute("INSERT INTO event VALUES (?, ?)", (sequence, canonical(event)))


_TRANSITIONS = {
    ("review", "pause"): "paused",
    ("paused", "resume"): "resuming",
    ("review", "stop"): "stopping",
    ("paused", "stop"): "stopping",
    ("resuming", "stop"): "stopping",
    ("saving", "stop"): "reconciling",
}


def control(path, session_id, params):
    """Acknowledge one command at one observed cursor. Never authorize Save here."""
    if (set(params) != {"session_id", "profile", "run_id", "sequence", "command"}
            or not session_id or params["session_id"] != session_id or params["profile"] != "default"
            or not isinstance(params["run_id"], str) or type(params["sequence"]) is not int
            or not 1 <= params["sequence"] < 32 or params["command"] not in ("pause", "resume", "stop")):
        return {"version": 1, "status": "invalid"}
    changed = {"version": 1, "status": "changed"}
    recorded = {"version": 1, "status": "recorded"}
    cursor, command = params["sequence"], params["command"]
    with transaction(path, write=True) as db:
        if not db.execute("SELECT 1 FROM run WHERE run_id = ? AND session_id = ?",
                          (params["run_id"], session_id)).fetchone():
            return changed
        steps = [json.loads(body)["kind"] for body, in db.execute(
            "SELECT body FROM event WHERE sequence BETWEEN ? AND ? ORDER BY sequence", (cursor, cursor + 1))]
        if not steps:
            return changed
        target = _TRANSITIONS.get((steps[0], command))
        if target is None:
            return changed
        if len(steps) == 2:
            return recorded if steps[1] == target else changed
        # Reserve enough journal space for a fresh review, Stop, Save and readback.
        if command == "pause" and cursor + 7 > 32:
            return changed
        if steps[0] == "review":
            row = db.execute("SELECT choice FROM review WHERE run_id = ?", (params["run_id"],)).fetchone()
            if not row or row[0] == "deny":
                return changed
            db.execute("DELETE FROM review WHERE run_id = ?", (params["run_id"],))
        append(db, target)
        return recorded


def submit(path, session_id, params, *, clock=now_ms):
    if (set(params) != {"session_id", "profile", "review", "choice"}
            or not session_id or params["profile"] != "default"
            or params["session_id"] != session_id
            or params["choice"] not in ("allow_once", "deny")
            or not isinstance(params["review"], dict)):
        return {"version": 1, "status": "invalid"}
    requested = canonical(params["review"])
    choice = params["choice"]
    with transaction(path, write=True) as db:
        row = db.execute("""
            SELECT review.body, review.expires_ms, review.choice
              FROM review JOIN run USING (run_id)
             WHERE run.session_id = ?
        """, (session_id,)).fetchone()
        if row is None or row[0] != requested:
            return {"version": 1, "status": "changed"}
        if row[2] is not None:
            return {"version": 1, "status": "recorded" if row[2] == choice else "decided"}
        if latest(db)["kind"] != "review":
            return {"version": 1, "status": "changed"}
        received = clock()
        if received >= row[1]:
            return {"version": 1, "status": "expired"}
        db.execute("UPDATE review SET choice = ?, received_ms = ? WHERE body = ?", (choice, received, requested))
        return {"version": 1, "status": "recorded"}
