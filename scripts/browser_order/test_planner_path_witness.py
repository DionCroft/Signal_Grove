"""Closed form path controls. All browser, HTTP and storage calls are simulated."""
from pathlib import Path
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, call, patch

import form_witness as witness
from planner_suite import expected_order


class PathWitnessTests(unittest.TestCase):
    def setUp(self):
        self.seed = "path-witness"
        self.catalogue = witness.read_catalogue(witness.render_catalogue(self.seed))
        self.items, self.fields = self.catalogue
        self.sku = expected_order(self.items)["sku"]
        self.states = [dict(sku=self.sku, quantity=q, pickup=p) for q, p in (
            (None, None), (3, None), (3, "B"), (2, "B"), (3, "A"), (3, "B"))]
        self.site = self.enterContext(patch.object(witness, "_ReadOnlySite"))
        self.verify = self.enterContext(patch.object(witness, "_verify_ledger"))
        self.enterContext(patch.object(witness, "fresh_navigation", return_value=True))
        self.enterContext(patch.object(witness, "catalogue_view", return_value=self.catalogue))
        self.site.return_value.configure_mock(gets=4, refused=0, url="http://127.0.0.1:1234/lab/path")
        self.browser = Mock()
        self.context = self.browser.new_context.return_value
        self.context.pages = []
        self.context.new_page.side_effect = self.new_page
        self.pages = []
        self.views = [self.states[:3], *[[state] for state in self.states[3:]]]

    def new_page(self):
        states = self.views[len(self.pages)]
        self.assertEqual([], self.context.pages)
        page = Mock(url=self.site.return_value.url)
        self.pages.append(page)
        self.context.pages.append(page)
        page.close.side_effect = lambda: self.context.pages.remove(page)

        def navigate(url):
            route = Mock(request=SimpleNamespace(method="GET", url=url, frame=page.main_frame,
                                                 is_navigation_request=lambda: True, redirected_from=None))
            self.context.route.call_args.args[1](route)
            route.continue_.assert_called_once_with()
            return SimpleNamespace(frame=SimpleNamespace(page=page))

        page.goto.side_effect = navigate
        page.evaluate.side_effect = ["body", ["body", [], "", ""], *[
            ["body", [s["sku"]], str(s["quantity"] or ""), s["pickup"] or ""] for s in states]]
        return page

    def capture(self):
        return witness.capture_path(self.browser, self.seed, Path("."), self.states)

    def test_three_steps_on_one_page_then_fresh_controls(self):
        result = self.capture()
        self.assertEqual(result, dict(items=self.items, fields=self.fields, states=self.states))
        for actual, supplied in zip(result["states"], self.states, strict=True):
            self.assertIsNot(actual, supplied)
        self.assertEqual(len(self.pages), 4)
        self.assertEqual([page.evaluate.call_count for page in self.pages], [5, 3, 3, 3])
        for page, state in zip(self.pages, self.states[2:], strict=True):
            page.goto.assert_called_once_with(self.site.return_value.url)
            self.assertEqual(page.locator.call_args_list,
                             [call("input[name=sku]"), call("#quantity"), call("#pickup")])
            page.locator.return_value.nth.assert_called_once_with(next(
                i for i, item in enumerate(self.items) if item["sku"] == self.sku))
            page.locator.return_value.fill.assert_called_once_with(str(state["quantity"]))
            page.locator.return_value.select_option.assert_called_once_with(value=state["pickup"])
            page.close.assert_called_once_with()
        self.context.close.assert_called_once_with()
        self.verify.assert_called_once_with(self.site.return_value.db_path)

    def test_invalid_path_stops_before_site_opens(self):
        valid = self.states
        other = next(i["sku"] for i in self.items if i["sku"] != self.sku)
        invalid = [tuple(valid), valid[:-1], [valid[1], valid[0], *valid[2:]],
                   valid[:3] + [valid[4], valid[3], valid[5]], valid + [valid[-1]]]
        for i, change in enumerate((dict(pickup="B"), dict(quantity=3.0), dict(sku=other),
                                    dict(quantity=True), dict(extra=1), dict(pickup="A"))):
            invalid.append([*valid[:i], dict(valid[i], **change), *valid[i + 1:]])
        for states in invalid:
            with self.subTest(states=states), self.assertRaises(AssertionError):
                witness.capture_path(self.browser, self.seed, Path("."), states)
        self.site.assert_not_called()

    def test_changed_quantity_stops_before_pickup_and_checks_ledger(self):
        self.views[0][1] = dict(self.states[1], quantity=2)
        with self.assertRaisesRegex(AssertionError, "live form"):
            self.capture()
        self.assertEqual(len(self.pages), 1)
        self.pages[0].locator.return_value.select_option.assert_not_called()
        self.pages[0].close.assert_called_once_with()
        self.context.close.assert_called_once_with()
        self.verify.assert_called_once_with(self.site.return_value.db_path)

    def test_wrong_request_count_or_server_refusal_invalidates_path(self):
        for gets, refused in ((3, 0), (6, 0), (4, 1)):
            self.pages.clear()
            self.site.return_value.configure_mock(gets=gets, refused=refused)
            with self.subTest(gets=gets, refused=refused), self.assertRaisesRegex(AssertionError, "site requests"):
                self.capture()
        self.assertEqual(self.verify.call_count, 3)
