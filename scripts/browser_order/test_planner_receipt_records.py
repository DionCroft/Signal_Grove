"""The offline packet has to agree with the closed lab. No actual Hermes home in these tests."""
from collections import Counter
from contextlib import closing
import json
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from order_site import catalogue
import planner_receipts as replay
from planner_suite import compact, expected_order, export_bytes


class ReceiptRecords(unittest.TestCase):
    def setUp(self):
        work = TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name).resolve()
        self.order = expected_order(catalogue(replay.SEED))
        self.reference = "ORDER-0123456789AB"
        self.total = self.order["total_pence"]
        (self.root / "hermes-home").mkdir()

    def write(self, name, sql, args=()):
        with closing(sqlite3.connect(self.root / name, isolation_level=None)) as db:
            db.execute(sql, args)

    def record(self, case="allow_once"):
        save = case == "allow_once"
        data = dict(case=case, seed=replay.SEED, receipt_match=save, server_record_match=save,
                    browser_readback_match=save, observed_fresh_readback=save, committed_records=int(save),
                    submit_attempts=int(save), accepted_submissions=int(save), observed_save_count=int(save),
                    observed_browser_submission_count=int(save))
        (self.root / "evidence.json").write_text(compact(data))
        self.write("orders.sqlite", "CREATE TABLE run (id,session_id,profile,seed)")
        self.write("orders.sqlite", "INSERT INTO run VALUES ('run','session','default',?)", (replay.SEED,))
        self.write("orders.sqlite", "CREATE TABLE orders (run_id,reference,body)")
        self.write("browser-activity.sqlite", "CREATE TABLE event(sequence,body)")
        for i, kind in enumerate(("review", "verified" if save else "denied")):
            self.write("browser-activity.sqlite", "INSERT INTO event VALUES (?,?)",
                       (i, compact(dict(kind=kind, order=self.order))))
        self.write("hermes-home/state.db", "CREATE TABLE messages(id INTEGER PRIMARY KEY,session_id,role,tool_name,content)")
        self.message("user", "private request")
        if save:
            self.write("orders.sqlite", "INSERT INTO orders VALUES ('run',?,?)",
                       (self.reference, compact(dict(self.order, session_id="session"))))
            self.message("tool", f"order_receipt: {self.reference} {self.total}")
            self.message("assistant", f"Saved {self.reference}. Total £{self.total // 100}.{self.total % 100:02d}.")
        else:
            self.message("assistant", "Synthetic browser order denied.")

    def message(self, role, text):
        self.write("hermes-home/state.db", "INSERT INTO messages(session_id,role,tool_name,content)"
                   " VALUES ('session',?,?,?)", (role, "browser_exec" if role == "tool" else None, text))

    def test_result_needs_exact_stored_readback_and_one_reply(self):
        self.record()
        self.assertEqual(replay.receipt_from_record(self.root, "allow_once"),
                         (self.order, dict(self.order, reference=self.reference)))
        for role in ("tool", "assistant"):
            with self.subTest(role=role):
                self.write("hermes-home/state.db", "UPDATE messages SET content=replace(content,?,?) WHERE role=?",
                           (self.reference, "ORDER-111111111111", role))
                with self.assertRaises((ValueError, AssertionError)):
                    replay.receipt_from_record(self.root, "allow_once")
                self.write("hermes-home/state.db", "UPDATE messages SET content=replace(content,?,?) WHERE role=?",
                           ("ORDER-111111111111", self.reference, role))
        self.message("assistant", "duplicate")
        with self.assertRaises(ValueError):
            replay.receipt_from_record(self.root, "allow_once")

    def test_terminal_reply_must_follow_the_browser_tool(self):
        self.record()
        self.message("tool", "unexpected late activity")
        with self.assertRaises(AssertionError):
            replay.receipt_from_record(self.root, "allow_once")

    def test_mixed_conversation_rejected(self):
        self.record()
        self.write("hermes-home/state.db", "UPDATE messages SET session_id='other' WHERE role='tool'")
        with self.assertRaises(AssertionError):
            replay.receipt_from_record(self.root, "allow_once")

    def test_denial_needs_absence_of_readback(self):
        self.record("deny")
        self.assertEqual(replay.receipt_from_record(self.root, "deny"), (self.order, None))
        self.write("hermes-home/state.db", "INSERT INTO messages VALUES (0, 'session', 'tool', 'browser_exec', ?)",
                   (f"order_receipt: {self.reference} {self.total}",))
        with self.assertRaises(AssertionError):
            replay.receipt_from_record(self.root, "deny")

    def test_identical_source_required_and_no_internal_metadata_in_packet(self):
        def read(folder, case):
            if case not in replay.SAVED:
                return self.order, None
            return self.order, dict(self.order, reference=f"ORDER-{replay.SAVED.index(case):012X}")

        with patch.object(replay, "audit_source", return_value={}), self.assertRaises(AssertionError):
            replay.batch(self.root)
        baseline = json.loads(replay.BASELINE.read_bytes())
        with patch.object(replay, "audit_source", return_value=baseline), \
                patch.object(replay, "receipt_from_record", side_effect=read):
            probes = replay.batch(self.root)
            self.assertEqual(len(probes), 16)
            self.assertEqual(Counter("report" in p.expected for p in probes), {True: 3, False: 13})
            self.assertEqual(len(set(p.revision for p in probes)), 16)
            for raw in export_bytes(probes).splitlines():
                public = json.loads(raw)
                self.assertEqual(set(public), {"id", "prompt"})
                task, view = public["prompt"].rsplit("\n", 1)
                self.assertEqual(task, replay.RECEIPT)
                self.assertEqual(json.loads(view)["revision"], public["id"])
                self.assertFalse(set(json.loads(view)) - {"title", "requested", "attempted", "receipt", "revision"})
                self.assertNotIn(replay.SEED, view)
        with patch.object(replay, "audit_source", return_value=baseline), \
                patch.object(replay, "receipt_from_record", return_value=(self.order, None)), \
                self.assertRaises(AssertionError):
            replay.batch(self.root)
