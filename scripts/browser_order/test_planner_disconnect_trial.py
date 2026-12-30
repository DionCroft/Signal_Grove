"""Connection evidence must describe a real gap at the intended browser step."""
from datetime import datetime
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
import unittest

from audit_disconnect import check_readback_window
from disconnect_trial import ViewerGap, audit_gap, lifecycle


class ZeroViewerProof(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.folder = Path(tmp.name)
        self.path = self.folder / "hermes-home" / "logs" / "agent.log"
        self.path.parent.mkdir(parents=True)
        self.zero = 1798600000000
        self.proof = dict(boundary="saved", peers_before=2, transition=4, monotonic_gap_ms=1510,
                          checked_ms=self.zero + 1520, same_epoch=True, original_receipt=True,
                          exact_event_replay=True, early_disconnect_retired=False, readback_without_clients=True)
        self.record = dict(android_prompt=True, case="phone_ack_lost_after_commit", disconnect_all=self.proof)
        self.events = [dict(at_ms=self.zero - 120, kind="saved"), dict(at_ms=self.zero + 2500, kind="verified")]
        self.trace = [(-500, True), (-400, True), (-50, False), (0, False), (1800, True), (3000, False)]

    def write(self, rows):
        with self.path.open("w", encoding="utf8") as log:
            for offset, opened in rows:
                date = datetime.fromtimestamp((self.zero + offset) / 1000).strftime("%Y-%m-%d %H:%M:%S,%f")[:-3]
                verb = "accepted" if opened else "closed"
                log.write(f"{date} INFO tui_gateway.ws: ws {verb} peer=synthetic-private-label\n")

    def test_gap_includes_descent_to_zero_and_reopen(self):
        self.write(self.trace)
        self.assertEqual(audit_gap(self.folder, self.record, self.events), (self.zero, self.zero + 1520))
        self.assertNotIn("private", str(lifecycle(self.folder)))
        for change in (dict(transition=1), dict(transition=True), dict(transition=6),
                       dict(checked_ms=self.zero + 1801), dict(monotonic_gap_ms=1400),
                       dict(monotonic_gap_ms=1800), dict(monotonic_gap_ms=1510.1)):
            with self.subTest(change=change), self.assertRaises(AssertionError):
                audit_gap(self.folder, dict(self.record, disconnect_all=dict(self.proof, **change)), self.events)

    def test_gateway_trace_must_close_every_viewer_and_stay_empty(self):
        for trace in (self.trace[1:], self.trace[:-1], self.trace[:-2],
                      self.trace[:4] + [(100, True), (200, False)] + self.trace[4:],
                      self.trace[:3] + [(2000, False)] + self.trace[4:],
                      self.trace[:4] + [(1499, True)] + self.trace[5:],
                      [(-500, True)] + self.trace + [(3200, False)]):
            self.write(trace)
            with self.subTest(trace=trace), self.assertRaises(AssertionError):
                audit_gap(self.folder, self.record, self.events)
        self.write(self.trace)
        with self.path.open("ab") as trace:
            trace.write(b"invalid INFO tui_gateway.ws: ws closed peer=ignored\n")
        with self.assertRaises(AssertionError):
            lifecycle(self.folder)

    def test_pending_allow_drop_must_resolve_before_timeout(self):
        self.write([(-900, True), *self.trace[:2], (-90, False), *self.trace[2:]])
        proof = dict(self.proof, peers_before=3, boundary="pending_allow", early_disconnect_retired=True,
                     readback_without_clients=False, transition=6)
        evidence = dict(self.record, case="pause_resume", android_prompt=False, disconnect_all=proof)
        events = [dict(kind="review", at_ms=self.zero - 100), dict(kind="paused", at_ms=self.zero + 1950)]
        audit_gap(self.folder, evidence, events)
        events[-1]["at_ms"] = events[0]["at_ms"] + 12_000
        with self.assertRaises(AssertionError):
            audit_gap(self.folder, evidence, events)

    def test_rejects_wrong_starting_count_and_no_checkpoint(self):
        self.write(self.trace[:1])
        gap = ViewerGap(self.folder, False, True)
        with self.assertRaises(AssertionError):
            gap.arm()
        with self.assertRaises(AssertionError):
            gap.before_reconnect(None, None)

    def test_receipt_request_and_result_must_both_be_inside_the_gap(self):
        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        db.execute("CREATE TABLE messages (id INTEGER PRIMARY KEY, role TEXT, timestamp REAL, tool_call_id TEXT)")
        db.executemany("INSERT INTO messages VALUES (?,?,?,?)", [
            (1, "assistant", 12.25, None), (2, "tool", 13.0, "call_lab_readback"), (3, "assistant", 14.0, None)])
        check_readback_window(db, (12000, 13500))
        for window in ((12500, 13500), (12000, 12999), (12000, 14000)):
            with self.assertRaises(AssertionError):
                check_readback_window(db, window)
        db.execute("UPDATE messages SET tool_call_id='other' WHERE id=2")
        with self.assertRaises(AssertionError):
            check_readback_window(db, (12000, 13500))
