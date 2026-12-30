"""Synthetic controller regressions. These checks need no browser or inference."""
import unittest
from types import SimpleNamespace

from browser_controller import fresh_navigation, receipt_reply, tab_result
from selector_scripts import review_script


class ReceiptTests(unittest.TestCase):
    def setUp(self):
        self.url = "http://127.0.0.1:1234/lab/" + "a" * 32 + "/receipt"
        self.reference = "ORDER-0123456789AB"
        self.tool = f"order_receipt: {self.reference} 716"
        self.fresh = (self.reference, dict(currency="GBP", total_pence=716))
        self.evidence = dict(receipt_match=True, server_record_match=True,
                             browser_readback_match=True, observed_fresh_readback=True,
                             committed_records=1, submit_attempts=1, accepted_submissions=1,
                             observed_save_count=1, observed_browser_submission_count=1)

    def test_tool_header_must_bind_this_tab_result_to_the_expected_url(self):
        line = "new_tab: " + "7A" * 16 + " " + self.url
        raw = line + "\n" + self.tool + "\n"
        self.assertEqual(tab_result(raw, self.url), self.tool)
        for result in (None, self.tool, raw + self.tool, raw.replace("receipt", "review"),
                       raw.replace("7A", "zz"), raw.replace("127.0", "127x0"), "extra\n" + raw):
            with self.assertRaises(AssertionError):
                tab_result(result, self.url)

    def test_delayed_redirect_and_existing_tabs_cannot_satisfy_readback(self):
        class Page:
            pass

        old, new = Page(), Page()
        for page in (old, new):
            page.main_frame = SimpleNamespace(page=page)
        before = {old}

        def response(page=new, url=self.url, redirected_from=None, method="GET", navigation=True, frame=None):
            request = SimpleNamespace(redirected_from=redirected_from, method=method,
                                      is_navigation_request=lambda: navigation)
            return SimpleNamespace(url=url, frame=frame or page.main_frame, request=request)

        for r in (response(old), response(url=self.url + "?other"), response(redirected_from=object()),
                  response(method="POST"), response(navigation=False), response(frame=SimpleNamespace(page=new, child=True))):
            self.assertFalse(fresh_navigation(r, self.url, before))
        self.assertTrue(fresh_navigation(response(), self.url, before))

    def test_no_success_without_exact_readback_and_counts(self):
        self.assertEqual(receipt_reply(self.tool, self.fresh, "£7.16", self.evidence),
                         f"Saved {self.reference}. Total £7.16.")
        for key, value in self.evidence.items():
            for replacement in ([False, 1, None] if value is True else [0, 2, True, 1.0, None]):
                with self.subTest(field=key, replacement=replacement), self.assertRaises(AssertionError):
                    receipt_reply(self.tool, self.fresh, "£7.16", dict(self.evidence, **{key: replacement}))

    def test_wrong_or_duplicate_result_cannot_produce_a_reply(self):
        for tool in (None, "", self.tool + "\n" + self.tool, self.tool + "0",
                     self.tool.replace(self.reference, "ORDER-999999999999")):
            with self.assertRaises(AssertionError):
                receipt_reply(tool, self.fresh, "£7.16", self.evidence)
        with self.assertRaises(AssertionError):
            receipt_reply(self.tool, self.fresh, "£7.26", self.evidence)
        for order in (dict(currency="USD", total_pence=716), dict(currency="GBP", total_pence=716.0)):
            with self.assertRaises(AssertionError):
                receipt_reply(self.tool, (self.reference, order), "£7.16", self.evidence)

    def test_only_four_fixed_review_operations_exist(self):
        choices = {review_script(i) for i in range(4)}
        self.assertEqual(len(choices), 4)
        for script in choices:
            self.assertNotIn("min(", script)
            self.assertNotIn("save", script)
            self.assertNotIn("__ROW__", script)
            compile(script, "fixed_browser_operation", "exec")
        for value in (False, True, -1, 4, 1.0, "0", None, {}, "request_save"):
            with self.assertRaises(ValueError):
                review_script(value)


if __name__ == "__main__":
    unittest.main()
