"""Offline tests for the form observer. No HTTP server or browser required."""
from itertools import permutations
from pathlib import Path
import sqlite3
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

import form_witness as witness
from order_site import catalogue
from planner_suite import expected_order


class FormWitnessTest(unittest.TestCase):
    def setUp(self):
        self.items = catalogue("witness-test")
        self.sku = expected_order(self.items)["sku"]
        self.states = [dict(sku=self.sku, quantity=q, pickup=p)
                       for q, p in [(None, "B"), (3, None), (3, "B"), (3, "B"), (2, "B")]]
        self.comparisons = [dict(sku=self.sku, quantity=q, pickup=p)
                            for q, p in [(2, "A"), (3, "B"), (3, "A"), (2, "B")]]
        self.url = "http://127.0.0.1:1234/lab/test"

    def test_paired_complete_forms_and_one_conflict(self):
        for conflict in [dict(quantity=2, pickup="B"), dict(quantity=3, pickup="A")]:
            states = self.states[:-1] + [dict(sku=self.sku, **conflict)]
            row = witness._validate(self.items, states)
            self.assertEqual(self.items[row]["sku"], self.sku)
        with self.assertRaises(AssertionError):
            witness._validate(self.items, self.states[:-1])

    def test_all_comparison_orders_use_the_same_winner(self):
        for order in permutations(self.comparisons):
            row = witness._validate_comparisons(self.items, list(order))
            self.assertEqual(self.items[row]["sku"], self.sku)

    def test_comparisons_reject_wrong_mix_before_opening_site(self):
        states = self.comparisons
        wrong = next(item["sku"] for item in self.items if item["sku"] != self.sku)
        changes = [dict(sku=wrong), dict(extra=True), dict(quantity=True), dict(quantity=2.0),
                   dict(quantity=None), dict(pickup=None), dict(pickup="C"), dict(pickup="A")]
        invalid = [states[:-1], self.states, tuple(states), states[:-1] + [None], states[:-1] + [{}]]
        invalid.extend(states[:-1] + [dict(states[-1], **change)] for change in changes)
        with patch.object(witness, "_ReadOnlySite") as site:
            for bad in invalid:
                with self.subTest(bad=bad), self.assertRaises(AssertionError):
                    witness.capture_comparisons(None, "witness-test", Path("."), bad)
            with self.assertRaises(AssertionError):
                witness.capture(None, "witness-test", Path("."), states)
            site.assert_not_called()

    def test_comparison_capture_preserves_observed_order_and_checks_ledger(self):
        browser = Mock()
        with (patch.object(witness, "_ReadOnlySite") as site,
              patch.object(witness, "_view") as view,
              patch.object(witness, "_verify_ledger") as verify):
            site.return_value.gets = 4
            site.return_value.refused = 0
            observed = [state.copy() for state in self.comparisons]
            view.side_effect = [((self.items, ["quantity", "pickup"]), state) for state in observed]
            result = witness.capture_comparisons(browser, "witness-test", Path("."), self.comparisons)
            self.assertEqual([call.args[3] for call in view.call_args_list], self.comparisons)
            for actual, returned in zip(observed, result["states"], strict=True):
                self.assertIs(actual, returned)
            browser.new_context.return_value.close.assert_called_once_with()
            verify.assert_called_once_with(site.return_value.db_path)

    def test_reject_changes_before_site_opens(self):
        wrong = next(item["sku"] for item in self.items if item["sku"] != self.sku)
        for changes in (dict(sku=wrong), dict(extra=True), dict(quantity=True), dict(quantity=2.0),
                        dict(quantity=3), dict(pickup="A"), dict(pickup=None)):
            with self.subTest(changes=changes), patch.object(witness, "_ReadOnlySite") as site:
                states = self.states[:-1] + [dict(self.states[-1], **changes)]
                with self.assertRaises(AssertionError):
                    witness.capture(None, "witness-test", Path("."), states)
                site.assert_not_called()

    def test_live_values_must_agree_with_expected(self):
        page = SimpleNamespace(url=self.url, evaluate=Mock())
        for expected in [dict(sku=None, quantity=None, pickup=None), *self.states]:
            page.evaluate.return_value = ["body", [expected["sku"]] if expected["sku"] else [],
                                          str(expected["quantity"] or ""), expected["pickup"] or ""]
            actual = witness._read(page, self.url, "body", expected)
            self.assertEqual(expected, actual)
            self.assertIsNot(expected, actual)
        for observed in (None, ["changed", [self.sku], "3", "B"], ["body", [self.sku] * 2, "3", "B"],
                         ["body", [self.sku], "03", "B"], ["body", [self.sku], "2", "B"],
                         ["body", [self.sku], "3", "A"], ["body", [], "3", "B"]):
            page.evaluate.return_value = observed
            with self.subTest(observed=observed), self.assertRaises(AssertionError):
                witness._read(page, self.url, "body", self.states[2])

    def test_only_one_direct_main_frame_get(self):
        page = SimpleNamespace(main_frame=object())
        request = dict(url=self.url, method="GET", frame=page.main_frame,
                       is_navigation_request=lambda: True, redirected_from=None)
        route = Mock(request=SimpleNamespace(**request))
        requests = []
        for _ in range(2):
            witness._route(route, page, self.url, requests)
        self.assertEqual([True, False], requests)
        route.continue_.assert_called_once_with()
        route.abort.assert_called_once_with()
        for change in (dict(method="POST"), dict(url=self.url + "/review"), dict(redirected_from=object()),
                       dict(frame=object()), dict(is_navigation_request=lambda: False)):
            route = Mock(request=SimpleNamespace(**dict(request, **change)))
            witness._route(route, page, self.url, [])
            route.continue_.assert_not_called()
            route.abort.assert_called_once_with()

    def test_site_rejects_post_even_without_browser_guard(self):
        site = object.__new__(witness._ReadOnlySite)
        site.prefix = "/lab/test"
        handler = object.__new__(site._handler())
        handler.send_error = Mock()
        for suffix in ("/review", "/save"):
            handler.path = site.prefix + suffix
            handler.do_POST()
        handler.path = site.prefix + "/receipt"
        handler.do_GET()
        self.assertEqual((0, 3), (site.gets, site.refused))
        handler.send_error.assert_called_with(405)

    def test_read_only_ledger_requires_all_three_tables_empty(self):
        tables = ("review", "submissions", "orders")
        path = Path("orders.sqlite")
        for changed in (None, *tables):
            db = sqlite3.connect(":memory:")
            for table in tables:
                db.execute(f"CREATE TABLE {table} (id INTEGER)")
            if changed:
                db.execute(f"INSERT INTO {changed} VALUES (1)")
            with patch.object(witness.sqlite3, "connect", return_value=db) as connect:
                if changed:
                    with self.assertRaises(AssertionError):
                        witness._verify_ledger(path)
                else:
                    witness._verify_ledger(path)
                connect.assert_called_once_with(path.resolve().as_uri() + "?mode=ro", uri=True)


if __name__ == "__main__":
    unittest.main()
