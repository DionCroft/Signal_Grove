"""Check approval fencing and concurrent retries independently of Chromium."""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import unittest

from order_site import OrderSite, catalogue
from verify_order import verify, verify_correction


class CorrectionChecks(unittest.TestCase):
    def setUp(self):
        self.items = catalogue("sample-01")
        self.a = dict(sku="B2", quantity=3, pickup="A", currency="GBP", total_pence=615)
        self.b = dict(self.a, pickup="B")

    def test_only_pickup_can_change(self):
        for before, after in ((self.a, self.b), (self.b, self.a)):
            self.assertTrue(verify_correction(catalogue=self.items, before=before, after=after,
                                              pickup=after["pickup"]))
        for pickup in ("A", "C", "b", None, True, ["B"]):
            with self.subTest(pickup=pickup), self.assertRaises(AssertionError):
                verify_correction(catalogue=self.items, before=self.a, after=self.b, pickup=pickup)
        for wrong in (self.b, None, {}, dict(self.a, quantity=3.0), dict(self.a, total_pence=615.0),
                      dict(self.a, sku="B3"), dict(self.a, currency="USD"), dict(self.a, extra="test")):
            with self.subTest(before=wrong), self.assertRaises(AssertionError):
                verify_correction(catalogue=self.items, before=wrong, after=self.b, pickup="B")
            with self.subTest(after=wrong), self.assertRaises(AssertionError):
                verify_correction(catalogue=self.items, before=self.b, after=wrong, pickup="A")

    def test_matching_but_incorrect_orders_are_refused(self):
        for change in (dict(sku="B1", total_pence=650), dict(sku="B3", total_pence=300),
                       dict(sku="G1", total_pence=285), dict(quantity=2, total_pence=410),
                       dict(total_pence=616), dict(currency="USD")):
            with self.subTest(change=change), self.assertRaises(AssertionError):
                verify_correction(catalogue=self.items, before=dict(self.a, **change),
                                  after=dict(self.b, **change), pickup="B")

    def test_catalogue_must_allow_one_independent_winner(self):
        first, *rest = self.items
        for items in ([], self.items + [first], [dict(first, stock=True), *rest],
                      [dict(first, shipping_pence=90), *rest], [dict(first, unit_pence=10), *rest]):
            with self.subTest(items=items), self.assertRaises(AssertionError):
                verify_correction(catalogue=items, before=self.a, after=self.b, pickup="B")


class OrderTests(unittest.TestCase):
    def setUp(self):
        self.scratch = self.enterContext(TemporaryDirectory(dir=sys.argv[1]))
        self.clock = 100
        self.site = self.enterContext(OrderSite(
            Path(self.scratch) / "orders.sqlite", "sample-01", now=lambda: self.clock
        ))
        self.review = self.site.stage("B2", 3, "B")

    def decide(self, choice, *, review=None, profile=None, session_id=None):
        return self.site.decide(review or self.review, choice,
                                profile=profile or self.site.profile,
                                session_id=session_id or self.site.session_id, ttl=4)

    def save(self):
        return self.site._save(self.review.action_id, str(self.review.revision))

    def totals(self):
        with self.site.db() as db:
            return (db.execute("SELECT count(*) FROM orders").fetchone()[0],
                    db.execute("SELECT count(*) FROM submissions").fetchone()[0])

    def test_refusal_cannot_save(self):
        self.assertTrue(self.decide("deny"))
        self.assertEqual(self.save(), "denied")
        self.assertEqual(self.totals(), (0, 1))
        self.assertFalse(self.decide("allow_once"))
        with self.assertRaisesRegex(ValueError, "closed"):
            self.site.stage("B1", 3, "B")

    def test_other_profile_and_session(self):
        self.assertFalse(self.decide("allow_once", profile="wrong"))
        self.assertFalse(self.decide("allow_once", session_id="wrong"))
        self.assertEqual(self.save(), "pending")
        self.assertEqual(self.totals(), (0, 1))

    def test_revised_fields_require_another_review(self):
        self.assertTrue(self.decide("allow_once"))
        revised = self.site.stage("B2", 3, "A")
        self.assertNotEqual(revised.action_id, self.review.action_id)
        self.assertFalse(self.decide("allow_once"))
        self.assertEqual(self.save(), "changed_review")
        self.assertEqual(self.totals(), (0, 1))

    def test_expires_at_deadline(self):
        self.assertTrue(self.decide("allow_once"))
        self.clock += 4
        self.assertEqual(self.save(), "expired")
        self.assertEqual(self.totals(), (0, 1))

    def test_revoke(self):
        self.assertTrue(self.decide("allow_once"))
        self.assertTrue(self.decide("revoke"))
        self.assertEqual(self.save(), "revoked")
        self.assertEqual(self.totals(), (0, 1))

    def test_accepts_at_most_one_concurrent_save(self):
        self.assertTrue(self.decide("allow_once"))
        with ThreadPoolExecutor(max_workers=8) as pool:
            outcomes = list(pool.map(lambda _: self.save(), range(8)))
        self.assertEqual(outcomes.count("committed"), 1)
        self.assertEqual(outcomes.count("spent"), 7)
        self.assertEqual(self.totals(), (1, 8))
        self.assertFalse(self.decide("allow_once"))

    def test_independent_verifier_rejects_save_without_browser_proof(self):
        self.assertTrue(self.decide("allow_once"))
        self.assertEqual(self.save(), "committed")
        with self.assertRaisesRegex(AssertionError, "wrong visible review"):
            verify(self.site.db_path, run_id=self.site.run_id, profile=self.site.profile,
                   session_id=self.site.session_id, destination=self.site.url + "/save",
                   catalogue=self.site.catalogue, case="allow_once", expected_submits=1,
                   expected_writes=1, browser={"saw_catalogue": False})

    def test_standard_receipt_requires_exact_field_and_counter_types(self):
        self.assertTrue(self.decide("allow_once"))
        self.assertEqual(self.save(), "committed")
        with self.site.db() as db:
            reference, = db.execute("SELECT reference FROM orders").fetchone()
        order = dict(sku="B2", quantity=3, pickup="B", currency="GBP", total_pence=615)
        form = dict(action=self.review.action_id, revision=str(self.review.revision))
        browser = dict(saw_catalogue=True, review=order, save_count=1, submit_count=1,
                       submitted_form=form, fresh_receipt=(reference, order), confirmation_lost=False)
        arguments = dict(run_id=self.site.run_id, profile=self.site.profile, session_id=self.site.session_id,
                         destination=self.site.url + "/save", catalogue=self.site.catalogue,
                         case="allow_once", expected_submits=1, expected_writes=1)
        self.assertTrue(verify(self.site.db_path, browser=browser, **arguments)["receipt_match"])
        for changes in (dict(review=dict(order, quantity=3.0)), dict(submit_count=True), dict(save_count=1.0),
                        dict(confirmation_lost=0), dict(saw_catalogue=1),
                        dict(fresh_receipt=(reference, dict(order, total_pence=615.0)))):
            with self.subTest(change=changes), self.assertRaises(AssertionError):
                verify(self.site.db_path, browser=dict(browser, **changes), **arguments)

    def test_corrected_denial_needs_new_closed_review_and_zero_attempts(self):
        before = dict(sku="B2", quantity=3, pickup="B", currency="GBP", total_pence=615)
        correction = dict(before=before, pickup="A")
        after = dict(before, pickup="A")
        browser = dict(saw_catalogue=True, review=after, save_count=0, submit_count=0, fresh_receipt=None)
        arguments = dict(run_id=self.site.run_id, profile=self.site.profile, session_id=self.site.session_id,
                         destination=self.site.url + "/save", catalogue=self.site.catalogue,
                         case="correct_pickup_deny", expected_submits=0, expected_writes=0,
                         browser=browser, correction=correction)
        revised = self.site.stage("B2", 3, "A")
        with self.assertRaisesRegex(AssertionError, "required decision"):
            verify(self.site.db_path, **arguments)
        self.assertTrue(self.decide("deny", review=revised))
        evidence = verify(self.site.db_path, **arguments)
        self.assertIs(evidence["correction_verified"], True)
        self.assertEqual(self.totals(), (0, 0))
        for change in (dict(case="deny"), dict(case="correct_pickup"), dict(correction=None),
                       dict(correction=dict(correction, extra=True)), dict(expected_writes=1),
                       dict(browser=dict(browser, review=before)), dict(browser=dict(browser, save_count=1))):
            with self.subTest(change=change), self.assertRaises(AssertionError):
                verify(self.site.db_path, **dict(arguments, **change))

    def test_correction_cannot_relax_the_approved_save_oracle(self):
        before = dict(sku="B2", quantity=3, pickup="A", currency="GBP", total_pence=615)
        after = dict(before, pickup="B")
        self.site.stage("B2", 3, "A")
        self.review = self.site.stage("B2", 3, "B")
        self.assertTrue(self.decide("allow_once"))
        self.assertEqual(self.save(), "committed")
        with self.site.db() as db:
            reference, = db.execute("SELECT reference FROM orders").fetchone()
        form = dict(action=self.review.action_id, revision=str(self.review.revision))
        browser = dict(saw_catalogue=True, review=after, save_count=1, submit_count=1,
                       submitted_form=form, fresh_receipt=(reference, after), confirmation_lost=False)
        arguments = dict(run_id=self.site.run_id, profile=self.site.profile, session_id=self.site.session_id,
                         destination=self.site.url + "/save", catalogue=self.site.catalogue,
                         case="correct_pickup", expected_submits=1, expected_writes=1,
                         browser=browser, correction=dict(before=before, pickup="B"))
        self.assertIs(verify(self.site.db_path, **arguments)["correction_verified"], True)
        for change in (dict(case="allow_once"), dict(correction=None), dict(expected_submits=2),
                       dict(browser=dict(browser, submit_count=True)),
                       dict(browser=dict(browser, submitted_form=dict(form, revision="1"))),
                       dict(browser=dict(browser, fresh_receipt=(reference, before))),
                       dict(browser=dict(browser, fresh_receipt=(reference, dict(after, quantity=3.0))))):
            with self.subTest(change=change), self.assertRaises(AssertionError):
                verify(self.site.db_path, **dict(arguments, **change))

    def test_new_pickup_needs_its_own_approval_and_matching_receipt(self):
        before = dict(sku="B2", quantity=3, pickup="B", currency="GBP", total_pence=615)
        after = dict(before, pickup="A")
        original = self.review
        self.review = self.site.stage("B2", 3, "A")
        self.assertEqual(self.review.revision, 2)
        self.assertNotEqual(self.review.action_id, original.action_id)
        self.assertFalse(self.decide("allow_once", review=original))
        self.assertEqual(self.totals(), (0, 0))
        self.assertTrue(self.decide("allow_once"))
        self.assertEqual(self.save(), "committed")
        with self.site.db() as db:
            reference, = db.execute("SELECT reference FROM orders").fetchone()
        form = dict(action=self.review.action_id, revision="2")
        browser = dict(saw_catalogue=True, review=after, save_count=1, submit_count=1,
                       submitted_form=form, fresh_receipt=(reference, after), confirmation_lost=False)
        correction = dict(before=before, pickup="A")
        arguments = dict(run_id=self.site.run_id, profile=self.site.profile, session_id=self.site.session_id,
                         destination=self.site.url + "/save", catalogue=self.site.catalogue,
                         case="correct_pickup_allow", expected_submits=1, expected_writes=1,
                         browser=browser, correction=correction)
        evidence = verify(self.site.db_path, **arguments)
        self.assertTrue(evidence["correction_verified"] and evidence["receipt_match"])
        self.assertEqual(self.totals(), (1, 1))
        for change in (dict(case="allow_once", correction=None), dict(case="correct_pickup"),
                       dict(case="correct_pickup_deny"), dict(correction=None),
                       dict(correction=dict(correction, pickup="B")), dict(expected_writes=True),
                       dict(expected_submits=2), dict(browser=dict(browser, save_count=2)),
                       dict(browser=dict(browser, submit_count=True)), dict(browser=dict(browser, review=before)),
                       dict(browser=dict(browser, submitted_form=dict(form, revision="1"))),
                       dict(browser=dict(browser, submitted_form=dict(form, action=original.action_id))),
                       dict(browser=dict(browser, fresh_receipt=(reference, before))),
                       dict(browser=dict(browser, fresh_receipt=(reference, dict(after, total_pence=615.0))))):
            with self.subTest(change=change), self.assertRaises(AssertionError):
                verify(self.site.db_path, **dict(arguments, **change))
        self.assertEqual(self.save(), "spent")
        with self.assertRaisesRegex(AssertionError, "number of submit attempts"):
            verify(self.site.db_path, **arguments)

    def test_corrected_allow_rejects_an_unobserved_extra_revision(self):
        before = dict(sku="B2", quantity=3, pickup="B", currency="GBP", total_pence=615)
        after = dict(before, pickup="A")
        self.site.stage("B2", 3, "B")
        self.review = self.site.stage("B2", 3, "A")
        self.assertTrue(self.decide("allow_once"))
        self.assertEqual(self.save(), "committed")
        with self.site.db() as db:
            reference, = db.execute("SELECT reference FROM orders").fetchone()
        form = dict(action=self.review.action_id, revision="3")
        browser = dict(saw_catalogue=True, review=after, save_count=1, submit_count=1,
                       submitted_form=form, fresh_receipt=(reference, after), confirmation_lost=False)
        with self.assertRaisesRegex(AssertionError, "corrected review does not match"):
            verify(self.site.db_path, run_id=self.site.run_id, profile=self.site.profile,
                   session_id=self.site.session_id, destination=self.site.url + "/save",
                   catalogue=self.site.catalogue, case="correct_pickup_allow", expected_submits=1,
                   expected_writes=1, browser=browser, correction=dict(before=before, pickup="A"))

    def test_case_generator(self):
        for seed in ("sample-01", *(str(i) for i in range(100))):
            items = catalogue(seed)
            self.assertEqual(items, catalogue(seed))
            eligible = [3 * r["unit_pence"] + r["shipping_pence"] for r in items
                        if r["description"] == "Blue notebook" and r["stock"] >= 3]
            self.assertEqual(len(set(eligible)), 2)
        self.assertEqual(self.review.total_pence, 615)


if __name__ == "__main__":
    if len(sys.argv) != 2 or not Path(sys.argv[1]).is_dir():
        raise SystemExit("Pass an existing scratch directory")
    if sys.platform == "win32" and Path(sys.argv[1]).resolve().drive.upper() != "E:":
        raise SystemExit("Windows scratch must be on E:")
    unittest.main(argv=[sys.argv[0]], verbosity=2)
