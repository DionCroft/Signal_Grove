"""Exercise the authenticated replay checks without starting Hermes or Chromium."""
from copy import deepcopy
import unittest

from gateway_order import check_receipt_replay


class ReceiptReplayTest(unittest.TestCase):
    def setUp(self):
        self.order = dict(sku="MUG", quantity=3, currency="GBP", pickup="B", total_pence=716)
        self.reference = "ORDER-0123456789AB"
        self.fresh = (self.reference, self.order)
        self.prefix = [dict(kind=kind) for kind in ("received", "gateway_started", "catalogue", "review")]
        self.tail = [dict(kind="saving"), dict(kind="saved"),
                     dict(kind="verified", reference=self.reference, order=self.order.copy())]

    def windows(self, tail):
        def window(events, cursor):
            return dict(run_id="fixture", verified_receipt=1, latest_sequence=cursor, events=deepcopy(events))

        latest = len(self.prefix) + len(tail)
        return (window(self.prefix, 4), window(tail, latest),
                window(self.prefix + tail, latest), window([], latest))

    def test_save_and_refusal_replay_independently(self):
        check_receipt_replay(*self.windows(self.tail), self.fresh)
        check_receipt_replay(*self.windows([dict(kind="denied")]), None)

    def test_each_snapshot_and_cursor_must_match(self):
        for index in range(4):
            for field, value in (("verified_receipt", True), ("verified_receipt", None),
                                 ("verified_receipt", 2), ("run_id", "different")):
                windows = self.windows(self.tail)
                windows[index][field] = value
                with self.assertRaises(AssertionError):
                    check_receipt_replay(*windows, self.fresh)
        for index in (1, 2, 3):
            windows = self.windows(self.tail)
            windows[index]["latest_sequence"] += 1
            with self.assertRaises(AssertionError):
                check_receipt_replay(*windows, self.fresh)
        for index in (2, 3):
            windows = self.windows(self.tail)
            windows[index]["events"].append(self.tail[-1])
            with self.assertRaises(AssertionError):
                check_receipt_replay(*windows, self.fresh)

    def test_consistent_but_false_receipt_is_rejected(self):
        for change in (dict(reference="ORDER-000000000000"), dict(order=dict(self.order, total_pence=1)),
                       dict(kind="saved")):
            tail = deepcopy(self.tail)
            tail[-1].update(change)
            with self.assertRaises(AssertionError):
                check_receipt_replay(*self.windows(tail), self.fresh)
        for tail in (self.tail[:-1], [dict(kind="saved", reference=self.reference), *self.tail]):
            with self.assertRaises(AssertionError):
                check_receipt_replay(*self.windows(tail), self.fresh)

    def test_no_reference_even_on_a_refusal_that_claims_a_save(self):
        for tail in (self.tail, [dict(kind="denied", reference=self.reference)], [dict(kind="verified")]):
            with self.assertRaises(AssertionError):
                check_receipt_replay(*self.windows(tail), None)


if __name__ == "__main__":
    unittest.main()
