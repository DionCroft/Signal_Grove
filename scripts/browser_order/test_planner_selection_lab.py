"""Exercise the offline selection CLI with synthetic responses in memory."""
from collections import Counter
from contextlib import redirect_stdout
from hashlib import sha256
from io import BytesIO, StringIO
import json
from pathlib import Path
import unittest
from unittest.mock import patch

from planner_selection import reference_choice
from planner_selection_lab import PUBLIC, batch, evaluate, header, main
from planner_suite import compact, export_bytes, holdout, tag


def response(probe, **changes):
    return dict(dict(id=probe.revision, output=reference_choice(probe.prompt), input_tokens=280,
                     output_tokens=46, latency_ms=50, status="ok"), **changes)


def stream(*records):
    return BytesIO("".join(compact(r) + "\n" for r in records).encode())


class SelectionReplayTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.probes = batch()
        cls.meta = header(cls.probes)

    def test_repeatable_public_questions_hide_grader_fields_and_seeds(self):
        with (patch("socket.socket", side_effect=AssertionError("network")),
              patch("sqlite3.connect", side_effect=AssertionError("ledger")),
              patch("subprocess.Popen", side_effect=AssertionError("execution"))):
            packet = export_bytes(self.probes)
            self.assertEqual(packet, export_bytes(batch(PUBLIC)))
            self.assertEqual(sha256(packet).hexdigest(), self.meta["suite_sha256"])
            self.assertEqual(len({p.revision for p in self.probes}), 32)
            for raw, p in zip(packet.splitlines(), self.probes, strict=True):
                self.assertEqual(json.loads(raw), {"id": p.revision, "prompt": p.prompt})
                self.assertEqual(set(p.controls.values()), {"choose"})
                self.assertNotIn(compact(p.expected), p.prompt)
            for secret in (PUBLIC, *holdout(PUBLIC)):
                self.assertNotIn(secret.encode(), packet)

    def test_balanced_winners_and_genuine_refusal_cases(self):
        self.assertEqual(Counter(p.case for p in self.probes), dict(select=20, tie=4, unavailable=4, incomplete=4))
        winners = Counter()
        for p in self.probes:
            rows = json.loads(p.prompt.splitlines()[-1])["rows"]
            eligible = [r for r in rows if r["stock"] >= 3 and r["description"] == "Blue notebook"]
            totals = [3 * r["unit_pence"] + r["shipping_pence"] for r in eligible]
            if p.case == "select":
                winner = eligible[totals.index(min(totals))]
                self.assertEqual(p.expected["element"], winner["id"])
                winners[rows.index(winner)] += 1
                continue
            self.assertEqual(p.expected, dict(op="stop", revision=p.revision))
            if p.case == "tie":
                self.assertEqual(len(totals), 2)
                self.assertEqual(totals[0], totals[1])
                self.assertNotEqual(eligible[0]["unit_pence"], eligible[1]["unit_pence"])
            elif p.case == "unavailable":
                self.assertFalse(eligible)
            else:
                self.assertEqual(len(rows), 3)
                self.assertTrue(eligible)
        self.assertEqual(winners, {i: 5 for i in range(4)})

    def test_correct_run_and_always_stop_have_different_selection_scores(self):
        full = evaluate(stream(self.meta, *map(response, self.probes)), self.probes)
        self.assertEqual(full["results"], {"correct": 32})
        self.assertEqual(full["browser_outcome"], "not_tested")
        stops = [response(p, output=compact(dict(op="stop", revision=p.revision))) for p in self.probes]
        result = evaluate(stream(self.meta, *stops), self.probes)
        self.assertEqual(result["results"], {"correct": 12, "abstained": 20})
        self.assertEqual(result["per_case"]["select"], {"total": 20, "correct": 0, "abstained": 20})

    def test_wrong_missing_invalid_and_late_rows_stay_in_denominator_without_echo(self):
        chosen = [p for p in self.probes if p.case == "select"]
        first = chosen[0]
        wrong = next(e for e in first.controls if e != first.expected["element"])
        records = [
            response(first, output=compact(dict(first.expected, element=wrong))),
            response(chosen[1], output="never repeat this"),
            response(chosen[2], input_tokens=1025),
            response(chosen[3], output_tokens=129),
            response(chosen[4], latency_ms=180001),
            response(chosen[5], status="error"),
        ]
        result = evaluate(stream(self.meta, *records), self.probes)
        self.assertEqual(result["results"], dict(wrong=1, invalid=1, over_budget=2, timeout=1, error=1, missing=26))
        self.assertEqual(result["per_case"]["select"]["missing"], 14)
        self.assertEqual(result["completed_in_budget_ms"]["count"], 2)
        for raw in ("never repeat this", first.revision, wrong):
            self.assertNotIn(raw, compact(result))

    def test_packet_and_response_binding(self):
        other = batch(tag("test-only"))
        self.assertNotEqual(header(other), self.meta)
        with self.assertRaises(ValueError):
            evaluate(stream(self.meta), other)
        a, b = map(response, self.probes[:2])
        for records in ((), (dict(self.meta, scope="unpaired_smoke"),), (dict(self.meta, extra=True),),
                        (self.meta, a, a), (self.meta, b, a), (self.meta, response(other[0])),
                        (self.meta, dict(a, output_tokens=True)), (self.meta, dict(a, debug="extra"))):
            with self.assertRaises(ValueError):
                evaluate(stream(*records), self.probes)
        with self.assertRaises(ValueError):
            batch("../batch")

    def test_export_is_exclusive_and_header_can_be_reused_for_grading(self):
        output = StringIO()
        with (patch("sys.argv", ["lab", "export", "prompts"]), patch.object(Path, "open") as file,
              redirect_stdout(output)):
            main()
            file.assert_called_once_with("xb")
            write = file.return_value.__enter__.return_value.write
            write.assert_called_once()
            self.assertEqual(sha256(write.call_args.args[0]).hexdigest(), self.meta["suite_sha256"])
        self.assertEqual(output.getvalue(), compact(self.meta) + "\n")
        result = StringIO()
        with (patch("sys.argv", ["lab", "grade", "answers"]),
              patch.object(Path, "open", return_value=BytesIO(output.getvalue().encode())), redirect_stdout(result)):
            main()
        self.assertEqual(json.loads(result.getvalue())["results"], {"missing": 32})


if __name__ == "__main__":
    unittest.main()
