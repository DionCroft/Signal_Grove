"""Durable, bounded observations published by the disposable fixture controller."""
from contextlib import closing, contextmanager
import json
import sqlite3
import time


class BrowserActivity:
    def __init__(self, path):
        self.path = path
        self._last_beat = 0.0
        with self._write() as connection:
            connection.executescript("""
                CREATE TABLE run (run_id TEXT PRIMARY KEY, session_id TEXT NOT NULL, heartbeat_ms INTEGER);
                CREATE TABLE event (sequence INTEGER PRIMARY KEY CHECK (sequence BETWEEN 1 AND 32), body TEXT NOT NULL);
            """)

    @contextmanager
    def _write(self):
        with closing(sqlite3.connect(self.path)) as connection, connection:
            yield connection

    def start(self, run_id, session_id):
        with self._write() as connection:
            connection.execute("INSERT INTO run (run_id, session_id) VALUES (?, ?)", (run_id, session_id))
        self.record("received")

    def record(self, kind, *, gateway_sequence=None, revision=None, order=None):
        with self._write() as connection:
            connection.execute("BEGIN IMMEDIATE")
            sequence, = connection.execute("SELECT count(*) + 1 FROM event").fetchone()
            event = {"sequence": sequence, "at_ms": time.time_ns() // 1_000_000, "kind": kind}
            if gateway_sequence is not None:
                event["gateway_sequence"] = gateway_sequence
            if revision is not None:
                event["revision"] = revision
            if order is not None:
                event["order"] = order
            connection.execute("INSERT INTO event VALUES (?, ?)", (sequence, json.dumps(event)))

    def pulse(self):
        now = time.monotonic()
        if now - self._last_beat < 1:
            return
        with self._write() as connection:
            connection.execute("UPDATE run SET heartbeat_ms = ?", (time.time_ns() // 1_000_000,))
        self._last_beat = now
