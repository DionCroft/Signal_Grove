"""The report must reject incomplete or inconsistent handoff evidence."""
from copy import deepcopy
import json
import unittest

from audit_controller_lease import check_history
from order_site import catalogue


class LeaseAuditTest(unittest.TestCase):
    def setUp(self):
        self.items = catalogue("sample-01")
        self.order = dict(sku="B2", quantity=3, pickup="B", currency="GBP", total_pence=615)
        self.events = [dict(kind=k) for k in ("received", "gateway_started", "catalogue", "review", "paused",
                                             "resuming", "review", "saving", "saved", "verified")]
        self.events[3].update(at_ms=100, revision=1, gateway_sequence=2, order=dict(self.order))
        self.events[4].update(at_ms=12100)
        self.events[6].update(at_ms=12115, revision=2, gateway_sequence=4, order=dict(self.order))
        self.offer = dict(revision=2, order=self.order, expires_ms=30000, id="second")
        self.grant = (3, "second", 1)

    def check(self, *, events=None, controller=None, offer=None, received=12120, case="pause_resume"):
        decision = (2, json.dumps(offer or self.offer), "deny" if case == "correct_pickup_deny" else "allow_once",
                    received, 30000)
        check_history(events or self.events, controller or self.grant, decision, self.items, case)

    def test_no_review_reuse(self):
        self.check()
        for missing in (4, 5, 6):
            with self.assertRaises(AssertionError):
                self.check(events=self.events[:missing] + self.events[missing + 1:])
        for change in (dict(revision=1), dict(gateway_sequence=2), dict(order=dict(self.order, quantity=2))):
            events = deepcopy(self.events)
            events[6].update(change)
            with self.assertRaises(AssertionError):
                self.check(events=events)

    def test_exact_seal_and_lease_generation(self):
        for row in ((1, "second", 1), (3, "first", 1), (3, None, 1), (3, "second", 2)):
            with self.assertRaises(AssertionError):
                self.check(controller=row)
        for changed in (dict(revision=1), dict(order=dict(self.order, quantity=3.0)), dict(expires_ms=40000)):
            with self.assertRaises(AssertionError):
                self.check(offer=dict(self.offer, **changed))
        for stamp in (12114, 30000):
            with self.assertRaises(AssertionError):
                self.check(received=stamp)

    def test_stop_before_dispatch_must_remove_approval(self):
        self.events[7:] = [dict(kind="stopping"), dict(kind="cancelled")]
        check_history(self.events, self.grant, None, self.items, "cancel_before_save")
        with self.assertRaises(AssertionError):
            self.check(case="cancel_before_save")
        with self.assertRaises(AssertionError):
            check_history(self.events, (3, None, 1), None, self.items, "cancel_before_save")

    def test_stop_during_commit_requires_reconciliation(self):
        with self.assertRaises(AssertionError):
            self.check(case="stop_during_save")
        self.events.insert(8, dict(kind="reconciling"))
        self.check(case="stop_during_save")
        self.events[-1]["kind"] = "cancelled"
        with self.assertRaises(AssertionError):
            self.check(case="stop_during_save")

    def test_timeout_denial_must_not_seal_or_transfer_early(self):
        self.events[5].update(revision=1, pickup="A")
        self.events[6]["order"]["pickup"] = "A"
        self.offer["order"]["pickup"] = "A"
        self.events[7:] = [dict(kind="denied")]
        controller = (3, None, 1)
        self.check(controller=controller, case="correct_pickup_deny")
        with self.assertRaises(AssertionError):
            self.check(case="correct_pickup_deny")
        self.events[4]["at_ms"] -= 1
        with self.assertRaises(AssertionError):
            self.check(controller=controller, case="correct_pickup_deny")
