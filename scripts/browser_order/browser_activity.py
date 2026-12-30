"""Durable, bounded observations published by the disposable fixture controller."""
from contextlib import closing, contextmanager
import json
import sqlite3
import time
from uuid import uuid4

from plugin.controller_lease import create_controller, handoff_state
from plugin.preview import PreviewBuffer
from plugin.review_inbox import append, canonical, latest, now_ms, transaction
from verify_order import matches_request


def _approved_phone_edit(db, site, prior, offer, boundary, received):
    """An explicit pickup change can supersede B only in the combined Android lab.

    Recheck the original instruction, the consumed phone observations and the
    two distinct reviews under the same write lock as the site handoff.
    """
    if (type(prior) is not dict or not matches_request(site.catalogue, prior.get("order"))
            or any(prior.get(k) != offer[k] for k in ("run_id", "session_id", "profile", "destination"))
            or prior.get("operation") != offer["operation"] or offer["operation"] != "save_order"
            or not prior.get("id") or prior["id"] == offer["id"]
            or type(prior.get("revision")) is not int or prior["revision"] != 1
            or type(offer["revision"]) is not int or offer["revision"] != 2
            or canonical(offer["order"]) != canonical(dict(prior["order"], pickup="A"))
            or boundary["sequence"] != 10 or received < boundary["at_ms"]
            or not db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='phone_steps'").fetchone()):
        return False
    consumed = db.execute("""
        SELECT p.sequence FROM phone_steps p JOIN event e USING (sequence)
        WHERE p.run_id=? AND p.session_id=? AND p.consumed=1 AND p.observation=e.body
        ORDER BY p.sequence
    """, (site.run_id, site.session_id)).fetchall()
    if consumed != [(3,), (4,), (5,), (6,)]:
        return False
    history = [json.loads(body) for body, in db.execute(
        "SELECT body FROM event WHERE sequence BETWEEN 7 AND 9 ORDER BY sequence")]
    if [event.get("kind") for event in history] != ["review", "paused", "resuming"]:
        return False
    original, _, change = history
    return (type(original.get("revision")) is int and original["revision"] == 1
            and canonical(original.get("order")) == canonical(prior["order"])
            and type(change.get("revision")) is int and change["revision"] == 1
            and change.get("pickup") == "A"
            and type(original.get("gateway_sequence")) is int
            and type(boundary.get("gateway_sequence")) is int
            and original["gateway_sequence"] < boundary["gateway_sequence"])


class BrowserActivity:
    def __init__(self, path, *, controller_lease=False, phone_steps=False):
        if phone_steps and controller_lease:
            raise ValueError("Planning and lease transfer are separate experiments")
        self.phone_steps = phone_steps
        self.path = path
        self._last_beat = 0.0
        self._preview = None
        with self._write() as connection:
            connection.executescript("""
                CREATE TABLE run (run_id TEXT PRIMARY KEY, session_id TEXT NOT NULL, heartbeat_ms INTEGER);
                CREATE TABLE event (sequence INTEGER PRIMARY KEY CHECK (sequence BETWEEN 1 AND 32), body TEXT NOT NULL);
                CREATE TABLE review (run_id TEXT PRIMARY KEY, revision INTEGER NOT NULL, body TEXT NOT NULL,
                    expires_ms INTEGER NOT NULL, choice TEXT CHECK (choice IN ('allow_once', 'deny')),
                    received_ms INTEGER);
            """)
            if controller_lease:
                create_controller(connection)
            if phone_steps:
                from plugin.phone_steps import create
                create(connection)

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

    def boundary(self):
        with transaction(self.path) as db:
            return latest(db)

    def step(self):
        return self.boundary()["kind"]

    @staticmethod
    def matches(expected, offer):
        identity = ("run_id", "session_id", "profile", "destination", "revision")
        fields = ("sku", "quantity", "pickup", "currency", "total_pence")
        return (all(offer[key] == getattr(expected, key) for key in identity)
                and canonical(offer["order"]) == canonical({key: getattr(expected, key) for key in fields}))

    def discard_preview(self):
        if self._preview is not None:
            self._preview.close()
            self._preview = None

    def offer_review(self, expected, order, *, gateway_sequence, lifetime_ms=35_000, preview=None):
        offer = {"id": uuid4().hex, "run_id": expected.run_id, "session_id": expected.session_id,
                 "profile": expected.profile, "revision": expected.revision, "operation": "save_order",
                 "destination": expected.destination, "order": order, "expires_ms": now_ms() + lifetime_ms}
        with transaction(self.path, write=True) as db:
            boundary = latest(db)
            first = "pickup_selected" if self.phone_steps else "catalogue"
            if boundary["kind"] not in (first, "resuming"):
                return None  # Stop won the race against the browser's fresh observation.
            if (not self.matches(expected, offer) or expected.profile != "default"
                    or not db.execute("SELECT 1 FROM run WHERE run_id = ? AND session_id = ?",
                                      (expected.run_id, expected.session_id)).fetchone()):
                raise ValueError("Review does not match the observed order or active session")
            if self.phone_steps and boundary["kind"] == first:
                if (boundary["sequence"] != 6 or boundary["gateway_sequence"] >= gateway_sequence
                        or any(boundary["page"][key] != order[key] for key in ("sku", "quantity", "pickup"))
                        or db.execute("SELECT sequence FROM phone_steps WHERE consumed=1 ORDER BY sequence").fetchall()
                        != [(3,), (4,), (5,), (6,)]):
                    raise ValueError("Phone proposals do not support this review")
            if boundary["kind"] == "resuming":
                previous = json.loads(db.execute("SELECT body FROM event WHERE sequence = ?",
                                                 (boundary["sequence"] - 2,)).fetchone()[0])
                requested = dict(previous["order"])
                if "pickup" in boundary:
                    requested["pickup"] = boundary["pickup"]
                if (previous["kind"] != "review" or previous["revision"] >= expected.revision
                        or previous["gateway_sequence"] >= gateway_sequence
                        or boundary.get("revision", previous["revision"]) != previous["revision"]
                        or canonical(requested) != canonical(order)):
                    raise ValueError("Refreshed page disagrees with the reviewed change")
            self.discard_preview()
            if preview is not None:
                # Only the controller and the lab RPC reader share the crop. The journal
                # transaction publishes its offer after the volatile buffer is complete.
                self._preview = PreviewBuffer()
                try:
                    self._preview.publish(offer, boundary["sequence"] + 1, preview)
                except (OSError, ValueError):
                    self.discard_preview()
            db.execute("INSERT INTO review VALUES (?, ?, ?, ?, NULL, NULL)",
                       (expected.run_id, expected.revision, canonical(offer), offer["expires_ms"]))
            append(db, "review", gateway_sequence=gateway_sequence, revision=expected.revision, order=order)
        return offer

    def invalidate_review(self, offer, previous, revised, order, *, gateway_sequence, site):
        """Retire a replaced form without offering the replacement or carrying over a grant."""
        identity = (site.run_id, site.profile, site.session_id, site.url + "/save")
        if (site.profile != "default" or type(previous.revision) is not int
                or not self.matches(previous, offer)
                or any((r.run_id, r.profile, r.session_id, r.destination) != identity for r in (previous, revised))
                or type(revised.revision) is not int or revised.revision <= previous.revision
                or previous.action_id == revised.action_id or type(gateway_sequence) is not int):
            return False
        fields = ("sku", "quantity", "pickup", "currency", "total_pence")
        if (canonical(order) != canonical({k: getattr(revised, k) for k in fields})
                or type(revised.quantity) is not int or type(revised.total_pence) is not int
                or revised.currency != "GBP" or revised.pickup not in ("A", "B")
                or not any(i["sku"] == revised.sku and 1 <= revised.quantity <= min(i["stock"], 99)
                           and revised.total_pence == revised.quantity * i["unit_pence"] + i["shipping_pence"]
                           for i in site.catalogue)):
            return False
        with transaction(self.path, write=True) as db:
            boundary = latest(db)
            if (not boundary or boundary["kind"] != "review" or boundary["sequence"] >= 32
                    or type(boundary["revision"]) is not int or boundary["revision"] != previous.revision
                    or canonical(boundary["order"]) != canonical(offer["order"])
                    or gateway_sequence <= boundary["gateway_sequence"]
                    or db.execute("SELECT run_id, session_id FROM run LIMIT 2").fetchall()
                    != [(site.run_id, site.session_id)]):
                return False
            row = db.execute("SELECT 1 FROM review WHERE run_id=? AND revision=? AND body=?",
                             (site.run_id, previous.revision, canonical(offer))).fetchone()
            # Site withdrawal precedes journal publication. If publishing fails, neither
            # the old action nor this replacement can pass the site's one-use check.
            if not row or not site.withdraw_pending(revised, "cancelled"):
                return False
            self.discard_preview()
            db.execute("DELETE FROM review WHERE run_id=?", (site.run_id,))
            append(db, "review_changed", revision=revised.revision, order=order,
                   gateway_sequence=gateway_sequence)
            return True

    def take_decision(self, offer, expected, site, *, prior_phone_review=None):
        if prior_phone_review is not None and not self.phone_steps:
            return "refused"
        return self.take_recorded_decision(self.path, offer, expected, site, prior_phone_review=prior_phone_review)

    @classmethod
    def take_recorded_decision(cls, path, offer, expected, site, *, prior_phone_review=None):
        """Serialize the controller's handoff against controls on the observed review.

        No browser command leaves until both the site grant and the journal commit.
        A crash here never triggers a retry. Only a fresh read can establish the result.
        """
        with transaction(path, write=True) as db:
            identity = (site.run_id, site.session_id)
            if (not identity[0] or not identity[1] or site.profile != "default"
                    or (expected.run_id, expected.session_id) != identity
                    or expected.profile != site.profile or not cls.matches(expected, offer)
                    or db.execute("SELECT run_id, session_id FROM run LIMIT 2").fetchall() != [identity]):
                return "refused"
            boundary = latest(db)
            if boundary is None:
                return "refused"
            step = boundary["kind"]
            if step != "review":
                # A journal event can never be a new Allow. Saving requires reconciliation.
                states = ("paused", "resuming", "stopping", "saving", "reconciling", "saved", "verified", "denied")
                return step if step in states else "refused"
            row = db.execute("""SELECT choice, received_ms FROM review
                                WHERE run_id = ? AND revision = ? AND body = ? AND expires_ms = ?""",
                             (site.run_id, expected.revision, canonical(offer), offer["expires_ms"])).fetchone()
            if (not row or type(boundary.get("revision")) is not int
                    or boundary["revision"] != expected.revision
                    or canonical(boundary.get("order")) != canonical(offer["order"])):
                return "refused"
            remaining = (offer["expires_ms"] - now_ms()) / 1000
            if remaining <= 0:
                return "expired"
            choice, received = row
            if choice is None:
                return "waiting"
            if (choice not in ("allow_once", "deny") or type(received) is not int
                    or not 0 <= received < offer["expires_ms"]):
                return "refused"
            # A witnessed page can still be wrong. Never issue a site grant for a failed task.
            if choice == "allow_once":
                if prior_phone_review is not None:
                    if not _approved_phone_edit(db, site, prior_phone_review, offer, boundary, received):
                        return "refused"
                elif not matches_request(site.catalogue, offer["order"]):
                    return "refused"
                state = handoff_state(db, offer["id"])
                if state != "ready":
                    return state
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
