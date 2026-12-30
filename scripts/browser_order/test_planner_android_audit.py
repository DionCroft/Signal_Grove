"""Reject missing, reordered or unsafe shadow evidence without starting a device."""
from contextlib import closing
import json
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
import unittest

from audit_android_catalogue import check_ledger, check_scores


class CatalogueAuditTests(unittest.TestCase):
    def setUp(self):
        self.digest = "b" * 64
        self.shadow = dict(packet_sha256="a" * 64, scores=[
            dict(mode=mode, dex_sha256=self.digest, verdict="wrong", would_pass=False, dispatched=False,
                 offline_checks=2, input_tokens=300, output_tokens=30, latency_ms=500, output="never publish")
            for mode in ("qwen", "lfm3")
        ])

    def test_allowlist_fields_and_reject_missing_or_replayed_model(self):
        report = check_scores(self.shadow, self.digest)
        self.assertNotIn("never publish", json.dumps(report))
        self.assertEqual(set(report), {"qwen", "lfm3"})
        first, second = self.shadow["scores"]
        for scores in ([], [first], [first, first], [second, first]):
            with self.subTest(scores=scores), self.assertRaises(AssertionError):
                check_scores(dict(self.shadow, scores=scores), self.digest)

    def test_no_dispatched_model_action_or_inconsistent_grade(self):
        first, second = self.shadow["scores"]
        for change in (dict(verdict="correct"), dict(dispatched=True), dict(would_pass=True),
                       dict(offline_checks=1), dict(output_tokens=True), dict(latency_ms=180001),
                       dict(input_tokens=1025), dict(dex_sha256="a" * 64)):
            with self.subTest(change=change), self.assertRaises(AssertionError):
                check_scores(dict(self.shadow, scores=[first, dict(second, **change)]), self.digest)

    def test_each_site_effect_and_wrong_identity_invalidate_observation(self):
        with TemporaryDirectory() as directory:
            folder = Path(directory).resolve()
            with closing(sqlite3.connect(folder / "orders.sqlite", isolation_level=None)) as db, \
                    closing(sqlite3.connect(folder / "browser-activity.sqlite", isolation_level=None)) as activity:
                db.executescript("CREATE TABLE run(id,session_id,profile,seed);"
                                 "INSERT INTO run VALUES ('a','b','default','sample-01');"
                                 "CREATE TABLE review(n);CREATE TABLE submissions(n);CREATE TABLE orders(n);")
                activity.executescript("CREATE TABLE run(run_id,session_id); INSERT INTO run VALUES ('a','b');"
                                       "CREATE TABLE event(sequence, body);")
                activity.executemany("INSERT INTO event VALUES (?,?)", [
                    (i, json.dumps(dict(kind=event)))
                    for i, event in enumerate(("received", "gateway_started", "catalogue"), 1)
                ])
                self.assertEqual(check_ledger(folder, "sample-01"), ("a", "b"))
                for table in ("review", "submissions", "orders"):
                    db.execute(f"INSERT INTO {table} VALUES(1)")
                    with self.subTest(table=table), self.assertRaises(AssertionError):
                        check_ledger(folder, "sample-01")
                    db.execute(f"DELETE FROM {table}")
                activity.execute("UPDATE run SET session_id='other'")
                with self.assertRaises(AssertionError):
                    check_ledger(folder, "sample-01")
