"""Synthetic tamper checks for the Android preparation and review journal."""
import json
import sqlite3
import unittest

from audit_phone_steps import PAGES, REFRESH, check_approval, check_outcome
from audit_previews import CHANGES, check_approved_edit, check_replacement
from order_site import catalogue


RUN = "a" * 32
DEST = f"http://127.0.0.1:1234/lab/{RUN}/save"
ORDER = dict(sku="B2", quantity=3, pickup="B", currency="GBP", total_pence=615)

EDITED = dict(ORDER, pickup="A")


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


class PhoneCorrectionAudit(unittest.TestCase):
    def setUp(self):
        path = ["received", "gateway_started", *PAGES, "review", "paused", "resuming", "review",
                "saving", "saved", "verified"]
        self.events = [dict(kind=k, at_ms=i * 10, gateway_sequence=i * 4) for i, k in enumerate(path, 1)]
        self.events[6].update(order=ORDER, revision=1)
        self.events[8].update(pickup="A", revision=1)
        self.events[9].update(order=EDITED, revision=2)
        self.events[-1].update(order=EDITED)
        self.evidence = dict(
            case="correct_pickup_allow", observed_control_tail=path[7:], confirmed_review_revision=2,
            confirmed_review_sequence=40, authenticated_review=True, browser_activity_recovered=True,
            android_process_restart_verified=False, client_disconnect_simulated=False,
            android_disconnected_after_save=False, browser_confirmation_lost=False, control_from_android=True,
            stop_before_confirmation=False, android_prompt_and_decision=True, order_attempts_before_decision=0,
            accepted_submissions=1, server_record_match=True, observed_fresh_readback=True, correction_verified=True,
            correction=dict(assisted=True, initial_pickup="B", corrected_pickup="A", stale_offer_rejected=True))
        scope = dict(run_id=RUN, session_id="lab", profile="default", destination=DEST, revision=2)
        self.saved = dict(scope, action_id="c" * 32, **EDITED)
        self.offer = dict(scope, operation="save_order", id="a" * 32, expires_ms=125, order=EDITED)
        self.site = dict(run_id=RUN, state="spent", body=json.dumps(self.saved))
        self.row = dict(run_id=RUN, revision=2, expires_ms=125, received_ms=105, choice="allow_once",
                        body=json.dumps(self.offer))

    def approve(self, *rows):
        return check_approval(self.evidence, self.events, (RUN, "lab"), rows, self.site)

    def edit(self, **changes):
        check_approved_edit(catalogue("sample-01"), self.events, dict(self.evidence, **changes), self.saved)

    def test_new_offer_is_the_only_authority(self):
        self.assertEqual(self.approve(self.row), DEST)
        prior = dict(self.row, revision=1, body=json.dumps(dict(self.offer, revision=1, order=ORDER)))
        for rows in ((prior,), (prior, self.row), (), (dict(self.row, choice="deny"),),
                     (dict(self.row, received_ms=99),), (dict(self.row, received_ms=111),),
                     (dict(self.row, body=json.dumps(dict(self.offer, order=ORDER))),)):
            with self.assertRaises(AssertionError):
                self.approve(*rows)

    def test_edit_requires_the_exact_corrected_order_and_replay(self):
        check_outcome(self.evidence, self.events)
        self.edit()
        for index, changes in ((6, dict(order=EDITED)), (8, dict(pickup="B")), (8, dict(revision=True)),
                               (9, dict(revision=1)), (9, dict(order=dict(EDITED, quantity=4))),
                               (9, dict(order=dict(EDITED, total_pence=614))), (12, dict(order=ORDER))):
            before = self.events[index]
            self.events[index] = dict(before, **changes)
            with self.subTest(index=index, changes=changes), self.assertRaises(AssertionError):
                self.edit()
            self.events[index] = before
        self.saved["pickup"] = "B"
        with self.assertRaises(AssertionError):
            self.edit()

    def test_missing_retirement_or_readback_blocks_an_edited_save(self):
        for changes in (dict(correction_verified=False), dict(observed_fresh_readback=False),
                        dict(order_attempts_before_decision=1), dict(accepted_submissions=2),
                        dict(correction=dict(self.evidence["correction"], stale_offer_rejected=False))):
            with self.subTest(changes=changes), self.assertRaises(AssertionError):
                self.edit(**changes)

    def test_page_replacements_are_not_approved_edits(self):
        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        db.executescript("""
            CREATE TABLE review (run_id TEXT, body TEXT, state TEXT, expires REAL);
            CREATE TABLE items (sku TEXT, description TEXT, stock INTEGER, unit_pence INTEGER, shipping_pence INTEGER);
        """)
        db.executemany("INSERT INTO items VALUES (:sku, :description, :stock, :unit_pence, :shipping_pence)",
                       catalogue("sample-01"))
        replacements = dict(observed_pickup_change=EDITED, observed_revision_change=ORDER,
                            observed_quantity_change=dict(ORDER, quantity=2, total_pence=410))
        for case in CHANGES:
            revised = replacements[case]
            self.assertEqual(REFRESH[case], (revised["quantity"], revised["pickup"]))
            with self.assertRaises(AssertionError):
                check_outcome(dict(self.evidence, case=case), self.events)
            evidence = dict(self.evidence, case=case, observed_control_tail=["review_changed"],
                            control_from_android=False, android_prompt_and_decision=False,
                            android_prompt=True, android_activity_verified=True, accepted_submissions=0,
                            receipt_match=False, server_record_match=False, browser_readback_match=False,
                            reply_matches_receipt=False, selector=dict(source="android_review_calculator"),
                            replacement=dict(verified=True, stale_offer_rejected=True, pending_allow_retired=False,
                                             android_disconnected_after_change=True))
            events = self.events[:7] + [dict(self.events[9], kind="review_changed", order=revised)]
            db.execute("DELETE FROM review")
            db.execute("INSERT INTO review VALUES (?, ?, 'cancelled', NULL)",
                       (RUN, json.dumps(dict(self.saved, **revised))))
            check_outcome(evidence, events)
            check_replacement(db, (RUN, "lab"), events, evidence)
            for other in set(CHANGES) - {case}:
                with self.assertRaises(AssertionError):
                    check_replacement(db, (RUN, "lab"), events, dict(evidence, case=other))
            for changes in (dict(android_prompt_and_decision=True), dict(receipt_match=True)):
                with self.assertRaises(AssertionError):
                    check_outcome(dict(evidence, **changes), events)
