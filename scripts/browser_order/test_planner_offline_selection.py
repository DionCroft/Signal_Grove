"""Synthetic response journals for the offline Android replay audit."""
from hashlib import sha256
from pathlib import Path
import unittest
from unittest.mock import patch

from audit_offline_selection import check
from planner_selection_lab import batch, header
from planner_constrained import header as constrained_header
from planner_suite import compact, export_bytes
from test_planner_selection_lab import response, stream


class OfflineSelectionTests(unittest.TestCase):
    def setUp(self):
        self.probes = batch()
        self.meta = header(self.probes)
        self.answers = list(map(response, self.probes))

    def test_android_packet_and_existing_public_bytes(self):
        digest = sha256(export_bytes(self.probes)).hexdigest()
        self.assertEqual(digest, "c69360b81f502b1d245159cf619f07e5e5af116ca00f267c1bdfa96954acf06f")
        runner = Path(__file__).parent / "android" / "NativeLlmBindings.java"
        self.assertIn(f'PACKET = "{digest}"', runner.read_text(encoding="utf-8"))

        constrained = constrained_header(self.probes)["suite_sha256"]
        self.assertIn(f'CONSTRAINED = "{constrained}"', runner.read_text(encoding="utf-8"))

    def test_all_accepted_choices_must_be_refused_against_a_new_observation(self):
        with (patch("socket.socket", side_effect=AssertionError("network")),
              patch("subprocess.Popen", side_effect=AssertionError("executor"))):
            report = check(stream(self.meta, *self.answers))
        self.assertEqual(report["by_task"]["selection"], dict(total=20, correct=20))
        self.assertEqual(report["by_task"]["refusal"], dict(total=12, correct=12))
        self.assertEqual(report["eligible_choices"], 20)
        self.assertEqual(report["stale_rejections"], 20)
        self.assertEqual(report["browser_operations"], 0)
        with (patch("audit_offline_selection.resolve", return_value=0),
              self.assertRaises(ValueError)):
            check(stream(self.meta, *self.answers))

    def test_failures_do_not_pass_or_leak(self):
        indices = [i for i, p in enumerate(self.probes) if p.case == "select"]
        self.answers[indices[0]]["output"] = "secret raw response"
        self.answers[indices[1]]["status"] = "timeout"
        self.answers[indices[2]]["output_tokens"] = 129
        self.answers[indices[3]]["output"] = compact(self.probes[indices[4]].expected)
        blocked = next(i for i, p in enumerate(self.probes) if p.case == "tie")
        self.answers[blocked]["output"] = compact(dict(self.probes[blocked].expected, op="choose",
                                                       element=next(iter(self.probes[blocked].controls))))
        result = check(stream(self.meta, *self.answers))
        self.assertEqual(result["eligible_choices"], 16)
        self.assertEqual(result["stale_rejections"], 16)
        self.assertEqual(result["by_task"]["refusal"], dict(total=12, correct=11, wrong=1))
        self.assertEqual(result["invalid_detail"], dict(invalid_json=1, invalid_revision=1))
        self.assertNotIn("secret raw response", compact(result))

    def test_reject_incomplete_and_changed_packets(self):
        for journal in (stream(self.meta, *self.answers[:-1]),
                        stream(dict(self.meta, scope="other"), *self.answers),
                        stream(self.meta, *reversed(self.answers))):
            with self.assertRaises(ValueError):
                check(journal)


if __name__ == "__main__":
    unittest.main()
