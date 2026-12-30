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
                             stop_before_confirmation=False, control_from_android=False, android_prompt_and_decision=True)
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

    def refusal(self, case):
        revoked = case == "revoked"
        self.events[7:] = [dict(kind="denied", reason=case, at_ms=100 if case == "expired" else 90)]
        self.site.update(state="revoked" if revoked else "cancelled", expires=None)
        self.offer.update(id="c" * 32)
        replay = dict(reconnected=True, hidden=True, late_choices_checked=2, site_state=self.site["state"])
        self.evidence.update(case=case, observed_control_tail=["denied"], refusal_replay=replay,
                             receipt_match=False, server_record_match=False, browser_readback_match=False,
                             reply_matches_receipt=False, accepted_submissions=0, android_prompt_and_decision=revoked)
        check_outcome(self.evidence, self.events)
        self.assertEqual(self.decide(**({} if revoked else dict(choice=None, received_ms=None))), DEST)

    def test_replay_cannot_relabel_or_reopen_a_closed_order(self):
        for case in ("wrong_profile", "expired", "revoked"):
            self.refusal(case)
            for changes in (dict(reconnected=False), dict(hidden=False), dict(late_choices_checked=1),
                            dict(late_choices_checked=2.0), dict(site_state="pending")):
                replay = dict(self.evidence["refusal_replay"], **changes)
                with self.subTest(case=case, changes=changes), self.assertRaises(AssertionError):
                    check_outcome(dict(self.evidence, refusal_replay=replay), self.events)
            for changes in (dict(refusal_replay=None), dict(android_prompt_and_decision=case != "revoked"),
                            dict(receipt_match=True), dict(reply_matches_receipt=True), dict(accepted_submissions=1)):
                with self.subTest(case=case, changes=changes), self.assertRaises(AssertionError):
                    check_outcome(dict(self.evidence, **changes), self.events)
            for reason in (None, "denied", "expired" if case != "expired" else "wrong_profile"):
                with self.subTest(case=case, reason=reason), self.assertRaises(AssertionError):
                    check_outcome(self.evidence, self.events[:-1] + [dict(self.events[-1], reason=reason)])
            del self.events[-1]["reason"]
            with self.assertRaises(AssertionError):
                check_outcome(self.evidence, self.events)

    def test_expiry_and_mismatch_have_no_recorded_decision_and_opposite_deadlines(self):
        for case in ("expired", "wrong_profile"):
            self.refusal(case)
            no_choice = dict(choice=None, received_ms=None)
            for changes in (dict(choice="deny"), dict(choice="allow_once"), dict(received_ms=75),
                            dict(body=json.dumps(dict(self.offer, profile="guest")))):
                with self.subTest(case=case, changes=changes), self.assertRaises(AssertionError):
                    self.decide(**{**no_choice, **changes})
            self.events[-1]["at_ms"] = 99 if case == "expired" else 100
            with self.assertRaises(AssertionError):
                self.decide(**no_choice)

    def test_withdrawal_must_end_site_authority(self):
        for case in ("expired", "wrong_profile", "revoked"):
            self.refusal(case)
            choice = {} if case == "revoked" else dict(choice=None, received_ms=None)
            closed = self.site.copy()
            for change in (dict(state="pending"), dict(state="spent"), dict(expires=100),
                           dict(state="cancelled" if case == "revoked" else "revoked")):
                self.site = dict(closed, **change)
                with self.subTest(case=case, change=change), self.assertRaises(AssertionError):
                    self.decide(**choice)

    def test_revocation_requires_a_valid_allow_once(self):
        self.refusal("revoked")
        for changes in (dict(choice="deny"), dict(choice=None, received_ms=None), dict(received_ms=101),
                        dict(received_ms=69), dict(received_ms=91)):
            with self.subTest(change=changes), self.assertRaises(AssertionError):
                self.decide(**changes)

    def test_explicit_deny_and_other_events_cannot_carry_a_closure_reason(self):
        self.events[7:] = [dict(kind="denied", at_ms=90)]
        self.evidence.update(case="deny", observed_control_tail=["denied"])
        check_outcome(self.evidence, self.events)
        for pos in (6, 7):
            events = self.events.copy()
            events[pos] = dict(events[pos], reason="expired")
            with self.assertRaises(AssertionError):
                check_outcome(self.evidence, events)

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
