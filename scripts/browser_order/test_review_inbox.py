"""Exercise the lab inbox independently of Hermes transport and browser state."""
from concurrent.futures import ThreadPoolExecutor
from copy import deepcopy
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import unittest

from browser_activity import BrowserActivity
from order_site import OrderSite
from plugin.review_inbox import submit


class InboxTests(unittest.TestCase):
    def setUp(self):
        self.directory = TemporaryDirectory(dir=SCRATCH)
        self.addCleanup(self.directory.cleanup)
        folder = Path(self.directory.name)
        self.site = OrderSite(folder / "orders.sqlite", "sample-01", profile="default", session_id="browser-session")
        self.addCleanup(self.site.server.server_close)
        self.activity = BrowserActivity(folder / "browser-activity.sqlite")
        self.activity.start(self.site.run_id, self.site.session_id)
        self.expected = self.site.stage("B2", 3, "B")
        order = {key: getattr(self.expected, key) for key in ("sku", "quantity", "pickup", "total_pence", "currency")}
        self.offer = self.activity.offer_review(self.expected, order)
        self.request = dict(session_id=self.site.session_id, profile="default", review=self.offer, choice="allow_once")
        self.expires = self.offer["expires_ms"]

    def submit(self, request, at=None):
        return submit(self.activity.path, self.site.session_id, request, clock=lambda: self.expires - 1 if at is None else at)["status"]

    def no_save(self):
        with self.site.db() as db:
            self.assertEqual(db.execute("SELECT count(*) FROM orders").fetchone(), (0,))
            self.assertEqual(db.execute("SELECT count(*) FROM submissions").fetchone(), (0,))

    def test_expired_never_records_a_decision(self):
        self.assertEqual(self.submit(self.request, at=self.expires), "expired")
        self.assertIsNone(self.activity.decision(self.offer))
        self.no_save()

    def test_field_change_and_wrong_target_do_not_record(self):
        for part, value in (("revision", 2), ("destination", "http://127.0.0.1:65535/save"),
                            ("profile", "other"), ("session_id", "other-session")):
            with self.subTest(part=part):
                wrong = deepcopy(self.request)
                wrong["review"][part] = value
                self.assertEqual(self.submit(wrong), "changed")
        wrong = {**self.request, "profile": "other"}
        self.assertEqual(self.submit(wrong), "invalid")
        self.assertIsNone(self.activity.decision(self.offer))
        self.no_save()

    def test_site_authorization_keeps_the_original_expiry(self):
        self.assertEqual(self.submit(self.request), "recorded")
        self.site.now = lambda: self.expires / 1000
        self.assertFalse(self.site.decide(self.expected, "allow_once", profile="default",
                                          session_id=self.site.session_id, deadline=self.expires / 1000))
        self.no_save()

    def test_only_first_choice_can_be_recorded(self):
        requests = [self.request, {**self.request, "choice": "deny"}]
        with ThreadPoolExecutor(max_workers=2) as executor:
            status = list(executor.map(self.submit, requests))
        self.assertCountEqual(status, ["recorded", "decided"])
        self.assertEqual(self.submit(requests[status.index("recorded")], at=self.expires), "recorded")
        self.no_save()

    def test_recorded_decision_cannot_approve_a_new_site_revision(self):
        self.assertEqual(self.submit(self.request), "recorded")
        self.site.stage("B2", 3, "A")
        self.assertFalse(self.site.decide(self.expected, "allow_once", profile="default", session_id=self.site.session_id))
        self.no_save()


if __name__ == "__main__":
    SCRATCH = Path(sys.argv.pop(1))
    unittest.main(verbosity=2)
