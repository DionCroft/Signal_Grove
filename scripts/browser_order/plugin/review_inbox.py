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
        received = clock()
        if received >= row[1]:
            return {"version": 1, "status": "expired"}
        db.execute("UPDATE review SET choice = ?, received_ms = ? WHERE body = ?", (choice, received, requested))
        return {"version": 1, "status": "recorded"}
