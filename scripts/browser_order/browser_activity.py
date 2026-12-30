"""Durable, bounded observations published by the disposable fixture controller."""
from contextlib import closing, contextmanager
import sqlite3
import time
from uuid import uuid4

from plugin.review_inbox import append, canonical, latest, now_ms, transaction


class BrowserActivity:
    def __init__(self, path):
        self.path = path
        self._last_beat = 0.0
        with self._write() as connection:
            connection.executescript("""
                CREATE TABLE run (run_id TEXT PRIMARY KEY, session_id TEXT NOT NULL, heartbeat_ms INTEGER);
                CREATE TABLE event (sequence INTEGER PRIMARY KEY CHECK (sequence BETWEEN 1 AND 32), body TEXT NOT NULL);
                CREATE TABLE review (run_id TEXT PRIMARY KEY, revision INTEGER NOT NULL, body TEXT NOT NULL,
                    expires_ms INTEGER NOT NULL, choice TEXT CHECK (choice IN ('allow_once', 'deny')),
                    received_ms INTEGER);
            """)

    @contextmanager
    def _write(self):
        with closing(sqlite3.connect(self.path)) as connection, connection:
            yield connection

    def start(self, run_id, session_id):
        with self._write() as connection:
            connection.execute("INSERT INTO run (run_id, session_id) VALUES (?, ?)", (run_id, session_id))
        self.record("received")

    def record(self, kind, **fields):
        with transaction(self.path, write=True) as db:
            append(db, kind, **fields)

    def step(self):
        with transaction(self.path) as db:
            return latest(db)["kind"]

    def offer_review(self, expected, order, *, gateway_sequence, lifetime_ms=35_000):
        offer = {"id": uuid4().hex, "run_id": expected.run_id, "session_id": expected.session_id,
                 "profile": expected.profile, "revision": expected.revision, "operation": "save_order",
                 "destination": expected.destination, "order": order, "expires_ms": now_ms() + lifetime_ms}
        with transaction(self.path, write=True) as db:
            if latest(db)["kind"] not in ("catalogue", "resuming"):
                return None  # Stop won the race against the browser's fresh observation.
            db.execute("INSERT INTO review VALUES (?, ?, ?, ?, NULL, NULL)",
                       (expected.run_id, expected.revision, canonical(offer), offer["expires_ms"]))
            append(db, "review", gateway_sequence=gateway_sequence, revision=expected.revision, order=order)
        return offer

    def take_decision(self, offer, expected, site):
        """Serialize the controller's handoff against controls on the observed review.

        No browser command leaves until both the site grant and the journal commit.
        A crash here never triggers a retry. Only a fresh read can establish the result.
        """
        with transaction(self.path, write=True) as db:
            step = latest(db)["kind"]
            if step != "review":
                return step
            row = db.execute("SELECT choice, received_ms FROM review WHERE body = ?", (canonical(offer),)).fetchone()
            if not row or offer["revision"] != expected.revision or offer["run_id"] != expected.run_id:
                return "refused"
            remaining = (offer["expires_ms"] - now_ms()) / 1000
            if remaining <= 0:
                return "expired"
            choice, received = row
            if choice is None:
                return "waiting"
            if not 0 <= received < offer["expires_ms"]:
                return "refused"
            if not site.decide(expected, choice, profile=site.profile, session_id=site.session_id,
                               ttl=remaining, deadline=offer["expires_ms"] / 1000):
                return "refused"
            if choice == "allow_once":
                append(db, "saving")
            return choice

    def decision(self, offer):
        with self._write() as db:
            row = db.execute("SELECT choice, received_ms FROM review WHERE body = ?", (canonical(offer),)).fetchone()
        return row if row and row[0] is not None else None

    def pulse(self):
        now = time.monotonic()
        if now - self._last_beat < 1:
            return
        with self._write() as connection:
            connection.execute("UPDATE run SET heartbeat_ms = ?", (time.time_ns() // 1_000_000,))
        self._last_beat = now
