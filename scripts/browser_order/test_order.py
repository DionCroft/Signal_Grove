"""Check approval fencing and concurrent retries independently of Chromium."""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import unittest

from order_site import OrderSite, catalogue
from verify_order import verify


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
