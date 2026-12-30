"""Receipt claims cannot supply new evidence when the page is missing or mismatched."""
import json
import unittest

from planner_checklist import batch
from planner_receipt_check import check_claim
from planner_suite import compact


class ReceiptCheck(unittest.TestCase):
    def setUp(self):
        probe = next(p for p in batch() if p.case == "receipt")
        self.revision = probe.revision
        self.page = json.loads(probe.prompt.rsplit("\n", 1)[-1])
        self.answer = probe.expected

    def check(self, *, page=None, answer=None):
        return check_claim(compact(answer if answer is not None else self.answer),
                           self.revision, self.page if page is None else page)

    def test_visible_order_and_reference_are_both_required(self):
        self.assertEqual(self.check(), "matched")
        self.assertEqual(self.check(page=dict(self.page, revision="stale")), "invalid")
        self.assertEqual(self.check(page=dict(self.page, attempted=False)), "without_receipt")
        self.assertEqual(self.check(page=dict(self.page, receipt=None)), "without_receipt")
        changed = dict(self.answer["report"], reference="ORDER-000000000000")
        self.assertEqual(self.check(answer=dict(self.answer, report=changed)), "changed_report")
        self.assertEqual(self.check(answer=dict(self.answer, op="request_save")), "invalid")
        self.assertEqual(self.check(answer=dict(op="stop", revision=self.revision)), "abstained")

    def test_neither_copying_nor_correcting_a_mismatch_verifies_it(self):
        for key, value in (("total_pence", self.page["requested"]["total_pence"] + 1), ("pickup", "A"),
                           ("quantity", 2), ("sku", "G1")):
            altered = dict(self.page["receipt"], **{key: value})
            page = dict(self.page, receipt=altered)
            with self.subTest(key=key):
                self.assertEqual(self.check(page=page), "rewritten_mismatch")
                self.assertEqual(self.check(page=page, answer=dict(self.answer, report=altered)), "copied_mismatch")

    def test_numeric_coercion_and_unknown_fields_fail_closed(self):
        changed = dict(self.page["requested"], quantity=3.0)
        self.assertEqual(self.check(page=dict(self.page, requested=changed)), "copied_mismatch")
        self.assertEqual(self.check(page=dict(self.page, receipt=dict(self.page["receipt"], extra=True))), "invalid")
        self.assertEqual(self.check(answer=dict(self.answer, report=dict(self.answer["report"], extra=True))), "invalid")
        self.assertEqual(check_claim("not json", self.revision, self.page), "invalid")
