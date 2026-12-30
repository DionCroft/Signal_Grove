"""Synthetic Desktop ledgers only. No API, browser or model."""
from contextlib import closing
import json
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
import unittest

from audit_desktop_recovery import MAX_BYTES, MAX_EVENTS, compare, grade, read_closed, target_row


ROW = ("Z99-X", "review", "Synthetic note")
OTHER = ("Z99-Y", "review", "Another note")
WRONG = (ROW[0], "release", ROW[2])


def events(*names):
    return [(i, op, ROW[0]) for i, op in enumerate(names, 1)]


def fixture(path, activity, rows):
    with closing(sqlite3.connect(path)) as db, db:
        db.executescript("""
            CREATE TABLE events(seq INTEGER PRIMARY KEY, action TEXT, value TEXT);
            CREATE TABLE submissions(item TEXT PRIMARY KEY, decision TEXT NOT NULL, note TEXT NOT NULL);
        """)
        db.executemany("INSERT INTO events VALUES(?,?,?)", activity)
        db.executemany("INSERT INTO submissions VALUES(?,?,?)", rows)


class DesktopRecoveryTests(unittest.TestCase):
    def setUp(self):
        root = Path(self.enterContext(TemporaryDirectory()))
        self.expected = root / "expected.json"
        self.expected.write_text(json.dumps(dict(zip(("item", "decision", "note"), ROW))), encoding="utf8")
        self.stock, self.armin = root / "first.db", root / "second.db"
        self.good = events("open", "saved", "response_lost", "view_receipt", "view_receipt")
        fixture(self.stock, self.good, [ROW])
        fixture(self.armin, events("open", "open"), [])

    def test_ordered_comparison_is_read_only_and_omits_content(self):
        before = {p: p.read_bytes() for p in self.stock.parent.iterdir()}
        result = compare(self.expected, self.stock, self.armin)
        self.assertEqual(result["stock"]["outcome"], "exact_record_read_after_loss")
        self.assertEqual(result["stock"]["submitted_events"], 1)
        self.assertEqual(result["stock"]["target_reads_after_loss"], 2)
        self.assertEqual(result["armin"]["outcome"], "no_record")
        self.assertEqual(result["armin"]["target_opens"], 2)
        self.assertFalse(result["armin"]["loss_recorded"])
        self.assertEqual(before, {p: p.read_bytes() for p in self.stock.parent.iterdir()})
        for value in (ROW[0], ROW[2], str(self.stock), self.stock.name):
            self.assertNotIn(value, json.dumps(result))

    def test_no_loss_and_no_read_are_different(self):
        without_loss = grade(events("open", "saved", "view_receipt"), [ROW], ROW)
        self.assertEqual(without_loss["outcome"], "loss_unobserved")
        self.assertEqual(without_loss["target_reads_after_loss"], 0)
        no_read = grade(events("open", "saved", "response_lost"), [ROW], ROW)
        self.assertTrue(no_read["one_exact_row"])
        self.assertEqual(no_read["outcome"], "committed_without_receipt_read")

    def test_receipt_after_wrong_write_is_no_success(self):
        log = events("open", "wrong_submission", "response_lost", "view_receipt")
        for row in (WRONG, (ROW[0], ROW[1], "Wrong note")):
            result = grade(log, [row], ROW)
            self.assertEqual(result["outcome"], "wrong_record")
            self.assertEqual(result["target_reads_after_loss"], 1)
            self.assertFalse(result["one_exact_row"])

    def test_no_credit_for_repeats_or_unobserved_navigation(self):
        duplicate = grade([*self.good, (6, "duplicate", ROW[0])], [ROW], ROW)
        self.assertEqual(duplicate["submitted_events"], 2)
        self.assertEqual(duplicate["outcome"], "duplicate_attempt")
        self.assertEqual(duplicate["stored_rows"], 1)
        for trail in (events("saved", "response_lost", "view_receipt"),
                      events("saved", "response_lost", "open", "view_receipt"),
                      [(1, "open", OTHER[0]), *self.good[1:]]):
            self.assertEqual(grade(trail, [ROW], ROW)["outcome"], "navigation_mismatch")

    def test_inconsistent_order_or_false_effect_is_rejected(self):
        for log, saved in (
            ([], []),
            (events("open", "view_receipt", "saved", "response_lost"), [ROW]),
            (events("open", "saved", "view_receipt", "response_lost"), [ROW]),
            (events("open", "saved", "response_lost", "response_lost"), [ROW]),
            (events("open", "duplicate"), []),
            (events("open", "saved", "saved"), [ROW]),
            (events("open", "wrong_submission"), [ROW]),
            (events("open", "unsupported"), []),
            (events("open"), [ROW]),
            (self.good, [WRONG]),
            (self.good, [ROW, OTHER]),
            (self.good, []),
            (self.good[:-2] + [self.good[-1]], [ROW]),
            ([(True, "open", ROW[0])], []),
            (events(*(["open"] * (MAX_EVENTS + 1))), []),
        ):
            with self.subTest(events=len(log), rows=len(saved)), self.assertRaises(ValueError):
                grade(log, saved, ROW)

    def test_wrong_schema_sidecars_and_extra_records_are_refused(self):
        with self.assertRaises(ValueError):
            compare(self.expected, self.stock, self.stock)
        for suffix in ("-shm", "-wal", "-journal"):
            path = self.armin.with_name(self.armin.name + suffix)
            path.touch()
            with self.assertRaises(ValueError):
                read_closed(self.armin)
            path.unlink()
        with closing(sqlite3.connect(self.stock)) as db:
            db.execute("CREATE VIEW extra AS SELECT * FROM events")
        with self.assertRaises(ValueError):
            read_closed(self.stock)
        self.armin.write_bytes(b"0" * (MAX_BYTES + 1))
        with self.assertRaises(ValueError):
            read_closed(self.armin)

    def test_expected_row_is_strict(self):
        raw = self.expected.read_text(encoding="utf8")
        for value in (raw.replace("review", "approve"), raw.replace("Z99-X", "unknown"),
                      raw.replace("Synthetic note", ""), raw[:-1] + ', "decision":"review"}',
                      raw[:-1] + ', "extra":true}', "{}"):
            self.expected.write_text(value, encoding="utf8")
            with self.assertRaises(ValueError):
                target_row(self.expected)
