"""Synthetic tamper checks for the Android preparation and review journal."""
import json
import unittest

from audit_phone_steps import PAGES, check_approval, check_outcome


RUN = "a" * 32
DEST = f"http://127.0.0.1:1234/lab/{RUN}/save"
ORDER = dict(sku="B2", quantity=3, pickup="B", currency="GBP", total_pence=615)


class PhoneAudit(unittest.TestCase):
    def setUp(self):
        kinds = ["received", "gateway_started", *PAGES, "review", "saving", "saved", "verified"]
        self.events = [dict(kind=k, at_ms=i * 10, gateway_sequence=i * 8) for i, k in enumerate(kinds, 1)]
        self.events[6].update(order=ORDER.copy(), revision=1)
        self.evidence = dict(case="allow_once", observed_control_tail=kinds[7:], confirmed_review_revision=1,
                             confirmed_review_sequence=56, authenticated_review=True, browser_activity_recovered=True,
                             android_process_restart_verified=False, client_disconnect_simulated=False,
                             android_disconnected_after_save=False, browser_confirmation_lost=False,
                             stop_before_confirmation=False, control_from_android=False)
        scope = dict(run_id=RUN, session_id="lab", profile="default", revision=1, destination=DEST)
        self.site = dict(run_id=RUN, state="spent", body=json.dumps(dict(scope, **ORDER)))
        self.offer = dict(scope, operation="save_order", expires_ms=100, order=ORDER.copy())

    def decide(self, **changes):
        row = dict(run_id=RUN, revision=1, expires_ms=100, choice="allow_once",
                   received_ms=75, body=json.dumps(self.offer))
        return check_approval(self.evidence, self.events, (RUN, "lab"), [dict(row, **changes)], self.site)

    def test_check_exact_decision(self):
        self.assertEqual(self.decide(), DEST)
        for changes in (dict(received_ms=69), dict(received_ms=81), dict(received_ms=100),
                        dict(choice="deny"), dict(run_id="b" * 32), dict(revision=2), dict(expires_ms=101)):
            with self.subTest(change=changes), self.assertRaises(AssertionError):
                self.decide(**changes)
        for changes in (dict(destination=DEST + "2"), dict(profile="guest"), dict(session_id="elsewhere"),
                        dict(order=dict(ORDER, quantity=2)), dict(revision=True), dict(operation="submit")):
            with self.subTest(change=changes), self.assertRaises(AssertionError):
                self.decide(body=json.dumps(dict(self.offer, **changes)))

    def test_reject_matching_stale_site_and_offer(self):
        self.events[7:] = [dict(kind="paused", at_ms=71), dict(kind="resuming", at_ms=72),
                           dict(self.events[6], at_ms=73, revision=2, gateway_sequence=60), *self.events[7:]]
        self.evidence.update(case="pause_resume", control_from_android=True, confirmed_review_revision=2,
                             confirmed_review_sequence=60, observed_control_tail=[e["kind"] for e in self.events[7:]])
        check_outcome(self.evidence, self.events)
        with self.assertRaises(AssertionError):
            self.decide()
        self.site["body"] = json.dumps(dict(json.loads(self.site["body"]), revision=2))
        with self.assertRaises(AssertionError):
            self.decide()
        self.offer.update(revision=2)
        self.assertEqual(self.decide(revision=2), DEST)

    def test_cannot_relabel_normal_completion_as_loss_or_stop(self):
        check_outcome(self.evidence, self.events)
        for case in ("phone_ack_lost_after_commit", "browser_confirmation_lost_after_commit", "stop_during_save"):
            with self.subTest(case=case), self.assertRaises(AssertionError):
                check_outcome(dict(self.evidence, case=case), self.events)
        for key in ("authenticated_review", "browser_activity_recovered", "client_disconnect_simulated",
                    "android_disconnected_after_save", "browser_confirmation_lost", "android_process_restart_verified",
                    "control_from_android", "stop_before_confirmation"):
            with self.subTest(key=key), self.assertRaises(AssertionError):
                check_outcome(dict(self.evidence, **{key: not self.evidence[key]}), self.events)

    def test_reconnect_requires_both_observations(self):
        record = dict(self.evidence, case="phone_ack_lost_after_commit", android_process_restart_verified=True,
                      client_disconnect_simulated=True, android_disconnected_after_save=True)
        check_outcome(record, self.events)
        for key in ("client_disconnect_simulated", "android_disconnected_after_save"):
            with self.subTest(key=key), self.assertRaises(AssertionError):
                check_outcome(dict(record, **{key: False}), self.events)

    def test_resume_change_requires_a_new_review_and_correct_pickup(self):
        self.events[7:] = [dict(kind="paused", at_ms=75), dict(kind="resuming", at_ms=80, pickup="A", revision=1),
                           dict(kind="review", order=dict(ORDER, pickup="A"), revision=2, at_ms=85, gateway_sequence=64),
                           dict(kind="denied", at_ms=90)]
        record = dict(self.evidence, case="correct_pickup_deny", control_from_android=True,
                      observed_control_tail=["paused", "resuming", "review", "denied"])
        check_outcome(record, self.events)
        for changes in (dict(order=ORDER), dict(at_ms=79), dict(gateway_sequence=56), dict(kind="paused")):
            rows = self.events.copy()
            rows[9] = dict(rows[9], **changes)
            with self.subTest(change=changes), self.assertRaises(AssertionError):
                check_outcome(record, rows)
