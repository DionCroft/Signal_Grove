"""Exercise the lab inbox independently of Hermes transport and browser state."""
from concurrent.futures import ThreadPoolExecutor
from copy import deepcopy
from pathlib import Path
import sys
import sqlite3
from tempfile import TemporaryDirectory
import unittest

from browser_activity import BrowserActivity
from hermes_driver import browser_scripts
from order_site import OrderSite
from plugin.review_inbox import control, submit, transaction


class InboxTests(unittest.TestCase):
    def setUp(self):
        self.directory = TemporaryDirectory(dir=SCRATCH)
        self.addCleanup(self.directory.cleanup)
        folder = Path(self.directory.name)
        self.site = OrderSite(folder / "orders.sqlite", "sample-01", profile="default", session_id="browser-session")
        self.addCleanup(self.site.server.server_close)
        self.activity = BrowserActivity(folder / "browser-activity.sqlite")
        self.activity.start(self.site.run_id, self.site.session_id)
        self.expected = self.site.stage("B2", 3, "B")
        order = {key: getattr(self.expected, key) for key in ("sku", "quantity", "pickup", "total_pence", "currency")}
        self.activity.record("gateway_started")
        self.activity.record("catalogue", gateway_sequence=1)
        self.offer = self.activity.offer_review(self.expected, order, gateway_sequence=2)
        self.request = dict(session_id=self.site.session_id, profile="default", review=self.offer, choice="allow_once")
        self.expires = self.offer["expires_ms"]

    def submit(self, request, at=None):
        return submit(self.activity.path, self.site.session_id, request, clock=lambda: self.expires - 1 if at is None else at)["status"]

    def no_save(self):
        with self.site.db() as db:
            self.assertEqual(db.execute("SELECT count(*) FROM orders").fetchone(), (0,))
            self.assertEqual(db.execute("SELECT count(*) FROM submissions").fetchone(), (0,))

    def control(self, command, sequence=4, **extra):
        params = dict(session_id=self.site.session_id, profile="default", run_id=self.site.run_id,
                      sequence=sequence, command=command)
        return control(self.activity.path, self.site.session_id, {**params, **extra})["status"]

    def take(self):
        return self.activity.take_decision(self.offer, self.expected, self.site)

    def test_controls_are_scoped_and_strict(self):
        for field, value in (("profile", "other"), ("session_id", "other"),
                             ("run_id", "another-run"), ("other", True)):
            self.assertNotEqual(self.control("stop", **{field: value}), "recorded")
        for cursor in (True, 3, 5, 4.0, "4", -1):
            self.assertNotEqual(self.control("pause", cursor), "recorded")
        self.assertEqual(self.control("resume"), "changed")
        self.assertEqual(self.control("allow_once"), "invalid")
        self.assertEqual(self.take(), "waiting")
        self.no_save()

    def test_pause_removes_pending_allow_and_requires_new_offer(self):
        self.assertEqual(self.submit(self.request), "recorded")
        self.assertEqual(self.control("pause"), "recorded")
        self.assertEqual(self.control("pause"), "recorded")
        self.assertEqual(self.control("stop"), "changed")
        self.assertEqual(self.take(), "paused")
        self.assertEqual(self.submit(self.request), "changed")
        self.assertEqual(self.control("resume", 5), "recorded")
        revised = self.site.stage("B2", 3, "B")
        renewed = self.activity.offer_review(revised, self.offer["order"], gateway_sequence=4)
        self.assertNotEqual(self.offer["id"], renewed["id"])
        self.assertEqual(self.submit(self.request), "changed")
        self.assertEqual(self.activity.take_decision(renewed, revised, self.site), "waiting")
        self.assertEqual(self.control("pause"), "recorded")  # Original cursor, no new pause.
        self.assertEqual(self.activity.step(), "review")
        self.no_save()

    def test_pickup_requires_exact_paused_revision_and_opposite_choice(self):
        self.assertEqual(self.control("resume_pickup_a", revision=1), "changed")
        self.assertEqual(self.control("pause"), "recorded")
        for command in ("resume_pickup_c", [], 1, "resume"):
            self.assertEqual(self.control(command, 5, revision=1), "invalid")
        for revision in (None, True, 1.0, "1", 0, -1, 2, {}):
            self.assertNotEqual(self.control("resume_pickup_a", 5, revision=revision), "recorded")
        for extra in ({}, {"revision": 1, "sku": "B1"}, {"revision": 1, "profile": "other"},
                      {"revision": 1, "session_id": "other"}, {"revision": 1, "run_id": "other"}):
            self.assertNotEqual(self.control("resume_pickup_a", 5, **extra), "recorded")
        self.assertEqual(self.control("resume_pickup_b", 5, revision=1), "changed")
        self.assertEqual(self.activity.step(), "paused")
        self.assertEqual(self.control("resume", 5), "recorded")
        self.assertEqual(self.control("resume_pickup_a", 5, revision=1), "changed")
        self.no_save()

    def test_only_exact_correction_replays_and_prior_allow_is_discarded(self):
        self.assertEqual(self.submit(self.request), "recorded")
        self.assertEqual(self.control("pause"), "recorded")
        for _ in range(2):
            self.assertEqual(self.control("resume_pickup_a", 5, revision=1), "recorded")
        self.assertEqual(self.control("resume", 5), "changed")
        self.assertEqual(self.control("resume_pickup_b", 5, revision=1), "changed")
        self.assertEqual(self.control("resume_pickup_a", 5, revision=2), "changed")
        event = self.activity.boundary()
        self.assertEqual((event["sequence"], event["pickup"], event["revision"]), (6, "A", 1))
        revised = self.site.stage("B2", 3, "A")
        order = dict(self.offer["order"], pickup="A")
        renewed = self.activity.offer_review(revised, order, gateway_sequence=3)
        self.assertNotEqual(renewed["id"], self.offer["id"])
        self.assertEqual(self.submit(self.request), "changed")
        self.assertEqual(self.activity.take_decision(renewed, revised, self.site), "waiting")
        self.assertEqual(self.submit(dict(self.request, review=renewed, choice="deny")), "recorded")
        self.assertEqual(self.activity.take_decision(renewed, revised, self.site), "deny")
        self.no_save()

    def test_changed_pickup_requires_fresh_page_and_stable_order(self):
        self.assertEqual(self.control("pause"), "recorded")
        self.assertEqual(self.control("resume_pickup_a", 5, revision=1), "recorded")
        original = self.offer["order"]
        revised = self.site.stage("B2", 3, "A")
        corrected = dict(original, pickup="A")
        for page, order, sequence in ((self.expected, original, 3), (revised, original, 3),
                                      (revised, corrected, 2), (revised, dict(corrected, quantity=3.0), 3)):
            with self.assertRaises(ValueError):
                self.activity.offer_review(page, order, gateway_sequence=sequence)
        for sku, qty, pickup in (("B2", 3, "B"), ("B2", 2, "A"), ("B1", 3, "A")):
            unexpected = self.site.stage(sku, qty, pickup)
            order = {k: getattr(unexpected, k) for k in original}
            with self.assertRaises(ValueError):
                self.activity.offer_review(unexpected, order, gateway_sequence=4)
        self.assertEqual(self.activity.step(), "resuming")
        self.assertEqual(self.submit(self.request), "changed")
        self.no_save()

    def test_allow_on_incorrect_first_page_or_inverse_correction_never_arms_save(self):
        for sku, pickup in (("B2", "A"), ("B1", "B")):
            with self.subTest(sku=sku, pickup=pickup):
                revised = self.site.stage(sku, 3, pickup)
                order = {key: getattr(revised, key) for key in self.offer["order"]}
                journal = BrowserActivity(self.activity.path.with_name("incorrect-" + sku + ".sqlite"))
                journal.start(self.site.run_id, self.site.session_id)
                journal.record("gateway_started")
                journal.record("catalogue", gateway_sequence=1)
                offer = journal.offer_review(revised, order, gateway_sequence=2)
                decision = submit(journal.path, self.site.session_id, dict(self.request, review=offer))
                self.assertEqual(decision["status"], "recorded")
                self.assertEqual(journal.take_decision(offer, revised, self.site), "refused")
                self.assertEqual(journal.step(), "review")
                with self.site.db() as db:
                    self.assertEqual(db.execute("SELECT state FROM review").fetchone()[0], "pending")
                self.no_save()

    def test_allow_on_corrected_a_never_arms_save(self):
        self.assertEqual(self.control("pause"), "recorded")
        self.assertEqual(self.control("resume_pickup_a", 5, revision=1), "recorded")
        revised = self.site.stage("B2", 3, "A")
        order = dict(self.offer["order"], pickup="A")
        renewed = self.activity.offer_review(revised, order, gateway_sequence=3)
        self.assertEqual(self.submit(dict(self.request, review=renewed)), "recorded")
        self.assertEqual(self.activity.take_decision(renewed, revised, self.site), "refused")
        with self.site.db() as db:
            self.assertEqual(db.execute("SELECT state FROM review").fetchone()[0], "pending")
        self.no_save()

    def test_stop_during_correction_wins(self):
        self.assertEqual(self.control("pause"), "recorded")
        self.assertEqual(self.control("resume_pickup_a", 5, revision=1), "recorded")
        self.assertEqual(self.control("stop", 6), "recorded")
        revised = self.site.stage("B2", 3, "A")
        order = dict(self.offer["order"], pickup="A")
        self.assertIsNone(self.activity.offer_review(revised, order, gateway_sequence=3))
        self.assertEqual(self.submit(self.request), "changed")
        self.assertEqual(self.take(), "stopping")
        self.no_save()

    def test_browser_plan_accepts_only_the_two_fixed_pickups(self):
        for pickup in ("C", "A'", "", "a", None, ["B"], True):
            with self.assertRaises(ValueError):
                browser_scripts(self.site.url, pickup=pickup)
        original = browser_scripts(self.site.url)
        revised = browser_scripts(self.site.url, pickup="A")
        self.assertIn("pickup.value = 'A'", revised["review"])
        self.assertEqual(dict(revised, review=revised["review"].replace("pickup.value = 'A'", "pickup.value = 'B'")),
                         original)

    def test_stop_during_refresh_prevents_the_new_review(self):
        self.assertEqual(self.control("pause"), "recorded")
        self.assertEqual(self.control("resume", 5), "recorded")
        self.assertEqual(self.control("stop", 6), "recorded")
        revised = self.site.stage("B2", 3, "B")
        self.assertIsNone(self.activity.offer_review(revised, self.offer["order"], gateway_sequence=4))
        self.assertEqual(self.take(), "stopping")
        self.assertTrue(self.site.withdraw_pending(revised, "cancelled"))
        self.assertFalse(self.site.decide(revised, "allow_once", profile="default", session_id=self.site.session_id))
        self.no_save()

    def test_stop_from_pause_cannot_resume(self):
        self.assertEqual(self.control("pause"), "recorded")
        self.assertEqual(self.control("stop", 5), "recorded")
        self.assertEqual(self.control("resume", 5), "changed")
        self.assertEqual(self.control("resume", 6), "changed")
        self.assertEqual(self.take(), "stopping")
        self.no_save()

    def test_deny_cannot_be_undone_by_controls(self):
        self.assertEqual(self.submit({**self.request, "choice": "deny"}), "recorded")
        self.assertEqual(self.control("pause"), "changed")
        self.assertEqual(self.control("stop"), "changed")
        self.assertEqual(self.take(), "deny")
        self.no_save()

    def test_stop_after_handoff_can_only_reconcile(self):
        self.assertEqual(self.submit(self.request), "recorded")
        self.assertEqual(self.take(), "allow_once")
        self.assertEqual(self.take(), "saving")
        self.assertEqual(self.control("stop"), "changed")
        self.assertEqual(self.control("pause", 5), "changed")
        self.assertEqual(self.control("stop", 5), "recorded")
        self.assertEqual(self.control("stop", 5), "recorded")
        self.assertEqual(self.take(), "reconciling")
        self.assertEqual(self.control("resume", 6), "changed")
        self.no_save()

    def test_racing_stop_and_save_have_one_winner(self):
        self.assertEqual(self.submit(self.request), "recorded")
        with ThreadPoolExecutor(max_workers=2) as executor:
            stop = executor.submit(self.control, "stop")
            grant = executor.submit(self.take)
            result = stop.result(), grant.result(), self.activity.step()
        self.assertIn(result, (("recorded", "stopping", "stopping"), ("changed", "allow_once", "saving")))
        with self.site.db() as db:
            self.assertEqual(db.execute("SELECT state FROM review").fetchone()[0],
                             "approved" if result[2] == "saving" else "pending")
        self.no_save()

    def test_reopened_journal_only_accepts_its_original_review(self):
        self.assertEqual(self.submit(self.request), "recorded")
        for statement in (
            "UPDATE run SET session_id = 'changed'",
            "UPDATE run SET run_id = 'changed'",
            "UPDATE review SET revision = 2",
            "UPDATE review SET expires_ms = expires_ms + 1",
            "UPDATE event SET body = json_set(body, '$.kind', 'allow_once') WHERE sequence = 4",
            "UPDATE event SET body = json_set(body, '$.order.pickup', 'A') WHERE sequence = 4",
            "UPDATE event SET body = json_set(body, '$.revision', 2) WHERE sequence = 4",
        ):
            with self.subTest(statement=statement):
                replica = self.activity.path.with_name("copy.sqlite")
                replica.write_bytes(self.activity.path.read_bytes())
                with transaction(replica, write=True) as db:
                    db.execute(statement)
                result = BrowserActivity.take_recorded_decision(replica, self.offer, self.expected, self.site)
                self.assertEqual(result, "refused")
        with self.site.db() as db:
            self.assertEqual(db.execute("SELECT state FROM review").fetchone(), ("pending",))
        self.no_save()

    def test_reopening_without_an_existing_journal_never_initializes_one(self):
        missing = self.activity.path.with_name("missing.sqlite")
        with self.assertRaises(sqlite3.OperationalError):
            BrowserActivity.take_recorded_decision(missing, self.offer, self.expected, self.site)
        self.assertFalse(missing.exists())
        self.no_save()

    def test_expired_never_records_a_decision(self):
        self.assertEqual(self.submit(self.request, at=self.expires), "expired")
        self.assertIsNone(self.activity.decision(self.offer))
        self.no_save()

    def test_field_change_and_wrong_target_do_not_record(self):
        for part, value in (("revision", 2), ("destination", "http://127.0.0.1:65535/save"),
                            ("profile", "other"), ("session_id", "other-session")):
            with self.subTest(part=part):
                wrong = deepcopy(self.request)
                wrong["review"][part] = value
                self.assertEqual(self.submit(wrong), "changed")
        wrong = {**self.request, "profile": "other"}
        self.assertEqual(self.submit(wrong), "invalid")
        self.assertIsNone(self.activity.decision(self.offer))
        self.no_save()

    def test_site_authorization_keeps_the_original_expiry(self):
        self.assertEqual(self.submit(self.request), "recorded")
        self.site.now = lambda: self.expires / 1000
        self.assertFalse(self.site.decide(self.expected, "allow_once", profile="default",
                                          session_id=self.site.session_id, deadline=self.expires / 1000))
        self.no_save()

    def test_only_first_choice_can_be_recorded(self):
        requests = [self.request, {**self.request, "choice": "deny"}]
        with ThreadPoolExecutor(max_workers=2) as executor:
            status = list(executor.map(self.submit, requests))
        self.assertCountEqual(status, ["recorded", "decided"])
        self.assertEqual(self.submit(requests[status.index("recorded")], at=self.expires), "recorded")
        self.no_save()

    def test_recorded_decision_cannot_approve_a_new_site_revision(self):
        self.assertEqual(self.submit(self.request), "recorded")
        self.site.stage("B2", 3, "A")
        self.assertFalse(self.site.decide(self.expected, "allow_once", profile="default", session_id=self.site.session_id))
        self.no_save()


if __name__ == "__main__":
    SCRATCH = Path(sys.argv.pop(1))
    unittest.main(verbosity=2)
