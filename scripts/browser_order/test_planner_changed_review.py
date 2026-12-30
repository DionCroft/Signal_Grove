"""A changed page closes one disposable approval without handing it to a new order."""
from concurrent.futures import ThreadPoolExecutor
from dataclasses import asdict, replace
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from audit_previews import check_replacement
from browser_activity import BrowserActivity
from order_site import OrderSite
from plugin.review_inbox import control, submit, transaction
from verify_order import verify_replacement


class ChangedReviewTests(unittest.TestCase):
    def setUp(self):
        scratch = TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        root = Path(scratch.name)
        # Exercise the real SQLite site, without binding or starting an HTTP server.
        with patch("order_site.ThreadingHTTPServer") as server:
            server.return_value.server_port = 12345
            self.site = OrderSite(root / "orders.sqlite", "sample-01", profile="default")
        self.activity = BrowserActivity(root / "activity.sqlite")
        self.activity.start(self.site.run_id, self.site.session_id)
        self.activity.record("gateway_started")
        self.activity.record("catalogue", gateway_sequence=1)
        self.previous = self.site.stage("B2", 3, "B")
        self.offer = self.activity.offer_review(self.previous, self.fields(self.previous), gateway_sequence=2)
        self.identity = dict(session_id=self.site.session_id, profile="default")

    @staticmethod
    def fields(review):
        return {k: getattr(review, k) for k in ("sku", "quantity", "pickup", "currency", "total_pence")}

    def decide(self, choice="allow_once"):
        request = dict(self.identity, review=self.offer, choice=choice)
        return submit(self.activity.path, self.site.session_id, request)["status"]

    def command(self, name):
        request = dict(self.identity, command=name, run_id=self.site.run_id, sequence=4)
        return control(self.activity.path, self.site.session_id, request)["status"]

    def invalidate(self, revised, **changes):
        request = dict(offer=self.offer, previous=self.previous, revised=revised, order=self.fields(revised),
                       gateway_sequence=3, site=self.site)
        return self.activity.invalidate_review(**dict(request, **changes))

    def snapshot(self):
        with transaction(self.activity.path) as journal, self.site.db() as site:
            for table in ("orders", "submissions"):
                self.assertEqual(site.execute(f"SELECT count(*) FROM {table}").fetchone(), (0,))
            return (journal.execute("SELECT * FROM event ORDER BY sequence").fetchall(),
                    journal.execute("SELECT * FROM review").fetchall(),
                    site.execute("SELECT body, state, expires FROM review").fetchall())

    def refused(self, revised, **changes):
        before = self.snapshot()
        try:
            self.assertIs(self.invalidate(revised, **changes), False)
        except ValueError:
            pass
        self.assertEqual(self.snapshot(), before)

    def closed(self, revised):
        events, rows, site = self.snapshot()
        self.assertEqual(len(events), 5)
        self.assertEqual(rows, [])
        self.assertEqual([row[1] for row in site], ["cancelled"])
        self.assertEqual(self.site.current_review(), revised)
        self.assertIs(verify_replacement(self.site.db_path, self.site.run_id, self.previous, revised), True)
        latest = self.activity.boundary()
        self.assertEqual((latest["kind"], latest["sequence"], latest["gateway_sequence"]),
                         ("review_changed", 5, 3))
        self.assertEqual((latest["revision"], latest["order"]), (revised.revision, self.fields(revised)))
        self.assertEqual(self.decide(), "changed")
        self.assertEqual(self.decide("deny"), "changed")
        self.assertFalse(self.site.decide(revised, "allow_once", **self.identity))
        self.assertNotEqual(self.activity.take_decision(self.offer, self.previous, self.site), "allow_once")
        self.refused(revised)

    def test_changed_pickup_retires_recorded_allow_and_rejects_replay(self):
        self.assertEqual(self.decide(), "recorded")
        revised = self.site.stage("B2", 3, "A")
        self.assertIs(self.invalidate(revised), True)
        self.closed(revised)
        self.assertEqual(self.command("stop"), "changed")

    def test_identical_fields_still_require_a_fresh_decision(self):
        revised = self.site.stage("B2", 3, "B")
        self.assertEqual(self.fields(revised), self.offer["order"])
        self.assertIs(self.invalidate(revised), True)
        self.closed(revised)

    def test_foreign_binding_changed_order_and_stale_sequence_preserve_both_stores(self):
        revised = self.site.stage("B2", 3, "A")
        for field in ("run_id", "session_id", "profile", "destination"):
            with self.subTest(field=field):
                self.refused(replace(revised, **{field: "foreign"}))
                self.refused(revised, previous=replace(self.previous, **{field: "foreign"}))
        self.refused(revised, offer=dict(self.offer, id="0" * 32))
        self.refused(revised, order=self.offer["order"])
        self.refused(revised, order=dict(self.fields(revised), quantity=3.0))
        for sequence in (1, 2, True, 3.0):
            with self.subTest(sequence=sequence):
                self.refused(revised, gateway_sequence=sequence)
        for revision in (True, 1.0):
            self.refused(revised, previous=replace(self.previous, revision=revision))
            self.refused(replace(revised, revision=revision))
        self.refused(self.previous)
        self.refused(replace(revised, revision=0))
        self.assertIs(self.invalidate(revised), True)
        self.closed(revised)

    def test_no_matching_journal_row_or_current_site_revision(self):
        revised = self.site.stage("B2", 3, "A")
        current = self.site.stage("B2", 2, "A")
        self.refused(revised)
        with transaction(self.activity.path, write=True) as db:
            db.execute("DELETE FROM review")
        self.refused(current, gateway_sequence=4)

    def test_pause_wins_before_change(self):
        revised = self.site.stage("B2", 3, "A")
        self.assertEqual(self.command("pause"), "recorded")
        self.refused(revised)
        self.assertEqual(self.activity.step(), "paused")

    def test_stop_and_change_have_one_winner(self):
        self.assertEqual(self.decide(), "recorded")
        revised = self.site.stage("B2", 3, "A")
        with ThreadPoolExecutor(max_workers=2) as pool:
            stop = pool.submit(self.command, "stop")
            change = pool.submit(self.invalidate, revised)
        if stop.result() == "recorded":
            self.assertIs(change.result(), False)
            self.assertEqual(self.activity.step(), "stopping")
            self.assertEqual(self.snapshot()[1], [])
        else:
            self.assertEqual(stop.result(), "changed")
            self.assertIs(change.result(), True)
            self.closed(revised)

    def test_recorded_deny_and_unclaimed_replacement_are_both_closed(self):
        self.assertEqual(self.decide("deny"), "recorded")
        revised = self.site.stage("B2", 3, "A")
        self.assertIs(self.invalidate(revised), True)
        self.closed(revised)

    def test_already_used_deny_cannot_be_reopened(self):
        self.assertEqual(self.decide("deny"), "recorded")
        self.assertEqual(self.activity.take_decision(self.offer, self.previous, self.site), "deny")
        with self.assertRaises(ValueError):
            self.site.stage("B2", 3, "A")
        self.refused(replace(self.previous, revision=2, action_id="other"))
        self.assertEqual(self.snapshot()[2][0][1], "denied")

    def test_non_integer_boundary_revision_cannot_match(self):
        revised = self.site.stage("B2", 3, "A")
        current = self.activity.boundary()
        for revision in (True, 1.0):
            with transaction(self.activity.path, write=True) as db:
                db.execute("UPDATE event SET body=? WHERE sequence=4", (json.dumps(dict(current, revision=revision)),))
            self.refused(revised)

    def test_ledger_requires_both_observations_and_cancelled_matching_row(self):
        revised = self.site.stage("B2", 3, "A")

        def check(before=self.previous, after=revised):
            return verify_replacement(self.site.db_path, self.site.run_id, before, after)

        with self.assertRaises(AssertionError):
            check()
        self.assertIs(self.invalidate(revised), True)
        before = self.snapshot()
        self.assertIs(check(), True)
        for edit in (dict(quantity=3.0), dict(pickup="A"), dict(sku="B1"), dict(revision=True),
                     dict(revision=1.0), dict(action_id=revised.action_id), dict(session_id="other")):
            with self.subTest(field=edit), self.assertRaises(AssertionError):
                check(before=replace(self.previous, **edit))
        with self.assertRaises(AssertionError):
            check(after=replace(revised, pickup="B"))
        self.assertEqual(before, self.snapshot())
        # Corrupt the price in both supplied and stored versions. Matching them is insufficient.
        wrong = replace(revised, total_pence=revised.total_pence + 1)
        with self.site.db(write=True) as db:
            db.execute("UPDATE review SET body=?", (json.dumps(asdict(wrong)),))
        with self.assertRaises(AssertionError):
            check(after=wrong)

    def test_completed_audit_binds_the_change_to_the_case_cursor_and_reconnect(self):
        revised = self.site.stage("B2", 2, "B")
        self.assertIs(self.invalidate(revised), True)
        with transaction(self.activity.path) as journal:
            events = [json.loads(row[0]) for row in journal.execute("SELECT body FROM event ORDER BY sequence")]
        proof = dict(verified=True, stale_offer_rejected=True, pending_allow_retired=False,
                     android_disconnected_after_change=True)
        evidence = dict(case="observed_quantity_change", confirmed_review_revision=2, confirmed_review_sequence=3,
                        android_prompt=True, android_activity_verified=True, android_prompt_and_decision=False,
                        replacement=proof)

        def audit(history=events, **changes):
            with self.site.db() as db:
                check_replacement(db, (self.site.run_id, self.site.session_id), history, dict(evidence, **changes))

        audit()
        for change in (dict(case="observed_revision_change"), dict(confirmed_review_revision=1),
                       dict(confirmed_review_sequence=2), dict(android_prompt_and_decision=True),
                       dict(replacement=dict(proof, android_disconnected_after_change=False))):
            with self.subTest(change=change), self.assertRaises(AssertionError):
                audit(**change)
        for field, value in (("quantity", 2.0), ("total_pence", self.previous.total_pence), ("pickup", "A")):
            wrong = dict(events[-1], order=dict(events[-1]["order"], **{field: value}))
            with self.subTest(field=field), self.assertRaises(AssertionError):
                audit(events[:-1] + [wrong])

    def test_ledger_rejects_even_unsuccessful_submissions_and_unrelated_orders(self):
        revised = self.site.stage("B2", 3, "A")
        self.assertIs(self.invalidate(revised), True)
        for statement in ("INSERT INTO submissions(run_id,outcome) VALUES ('other','refused')",
                          "INSERT INTO orders VALUES ('other','ORDER-000000000001','{}')"):
            with self.site.db(write=True) as db:
                db.execute(statement)
            with self.subTest(statement=statement), self.assertRaises(AssertionError):
                verify_replacement(self.site.db_path, self.site.run_id, self.previous, revised)
            with self.site.db(write=True) as db:
                db.execute("DELETE FROM submissions")
