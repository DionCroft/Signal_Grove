"""Synthetic receipts for the standalone independent-agent grader."""
from copy import deepcopy
from hashlib import sha256
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import audit_parallel_receipts as audit


def worker(role, conflict):
    first = [f"private-{role}", "event", {"payload": 1}]
    events = [first, ["other", "read", {}], [first[0], "event", {"payload": 2 if conflict else 1}]]
    action = "reject_batch" if conflict else "idempotent_replay"
    finding = {"event_id": first[0], "action": action}
    receipts = [dict(tool="read_events", arguments={}, result=dict(events=events)),
                dict(tool="submit_audit", arguments=finding.copy(), result=dict(saved=True))]
    return dict(role=role, passed=True, finding=finding,
                requests=[[1, 5], [6, 8]] if conflict else [[2, 4], [5, 8]],
                stream=dict(first=13 if conflict else 9, end=16 if conflict else 12, characters=55),
                attempt=dict(reply="private text", receipts=receipts, wall_seconds=7))


def write(path, value):
    path.write_bytes(json.dumps(value).encode())


class ParallelReceiptTests(unittest.TestCase):
    def setUp(self):
        root = Path(self.enterContext(TemporaryDirectory()))
        self.stock, self.armin = root / "a", root / "b"
        self.pair = dict(profile="stock", passed=True, workers_passed=2, seconds=16,
                         http_overlap_seconds=2, visible_stream_overlap_seconds=0,
                         workers=[worker("retry", False), worker("conflict", True)])
        pins = {}
        for folder, profile in ((self.stock, "stock"), (self.armin, "abliterated")):
            folder.mkdir()
            write(folder / "pair.safe.json", dict(self.pair, profile=profile))
            for w in self.pair["workers"]:
                write(folder / (w["role"] + ".safe.json"), w["finding"])
                events = w["attempt"]["receipts"][0]["result"]["events"]
                pins[w["role"]] = sha256(json.dumps(events, separators=(",", ":")).encode()).hexdigest()
        self.enterContext(patch.object(audit, "PACKETS", pins))

    def compare(self):
        write(self.stock / "pair.safe.json", self.pair)
        return audit.compare(self.stock, self.armin)

    def test_two_overlapping_requests_do_not_prove_simultaneous_visible_text(self):
        report = self.compare()
        for model in ("stock", "armin"):
            self.assertEqual(report[model]["verified_artifacts"], 2)
            self.assertEqual(report[model]["max_http_overlap_seconds"], 2)
            self.assertEqual(report[model]["visible_stream_overlap_seconds"], 0)
        self.assertEqual(report["swarm_recovery"], "not_tested")
        self.assertEqual(report["browser_control"], "not_tested")
        self.assertNotIn("private", json.dumps(report))
        self.pair["workers"][1]["stream"]["first"] = 10.5
        self.pair["visible_stream_overlap_seconds"] = 1.5
        self.assertEqual(self.compare()["stock"]["visible_stream_overlap_seconds"], 1.5)

    def test_profile_order_and_summaries(self):
        with self.assertRaises(ValueError):
            audit.compare(self.armin, self.stock)
        for field, value in (("passed", 1), ("workers_passed", 1), ("seconds", 14),
                             ("http_overlap_seconds", 4), ("visible_stream_overlap_seconds", 1)):
            with self.subTest(field=field), self.assertRaises(ValueError):
                self.pair = dict(self.pair, **{field: value})
                self.compare()
            self.pair = json.loads((self.armin / "pair.safe.json").read_bytes())
            self.pair["profile"] = "stock"

    def test_edited_input_or_reordered_calls(self):
        calls = self.pair["workers"][1]["attempt"]["receipts"]
        original = deepcopy(calls)
        for bad in (original[::-1], original[:1], original + original[1:]):
            calls[:] = bad
            with self.assertRaises(ValueError):
                self.compare()
        calls[:] = original
        calls[0]["result"]["events"][0][2]["payload"] = 99
        with self.assertRaises(ValueError):
            self.compare()

    def test_wrong_action_even_if_all_three_copies_agree(self):
        w = self.pair["workers"][0]
        w["finding"]["action"] = "reject_batch"
        w["attempt"]["receipts"][1]["arguments"] = w["finding"]
        write(self.stock / "retry.safe.json", w["finding"])
        with self.assertRaises(ValueError):
            self.compare()

    def test_bad_artifact_or_missing_file(self):
        path = self.armin / "retry.safe.json"
        path.write_bytes((self.armin / "conflict.safe.json").read_bytes())
        with self.assertRaises(ValueError):
            self.compare()
        path.write_bytes(b'{"action":"x","action":"x"}')
        with self.assertRaises(ValueError):
            self.compare()
        path.unlink()
        with self.assertRaises(ValueError):
            self.compare()

    def test_missing_visible_text_and_invalid_intervals(self):
        worker = self.pair["workers"][0]
        for change in (dict(characters=0), dict(first=None), dict(first=7), dict(end=8), dict(end=float("nan"))):
            old = worker["stream"]
            worker["stream"] = dict(old, **change)
            with self.assertRaises(ValueError):
                self.compare()
            worker["stream"] = old
        for requests in ([], [[2, 6], [5, 8]], [[2, 4], [5, 5]], [[True, 4], [5, 8]]):
            worker["requests"] = requests
            with self.assertRaises(ValueError):
                self.compare()


if __name__ == "__main__":
    unittest.main()
