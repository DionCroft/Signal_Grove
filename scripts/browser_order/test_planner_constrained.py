"""Public constrained selection replay using only synthetic responses in memory."""
from contextlib import redirect_stdout
from hashlib import sha256
from io import BytesIO, StringIO
import json
from pathlib import Path
import unittest
from unittest.mock import patch

import planner_constrained as replay
from planner_selection import reference_choice
from planner_selection_lab import batch, header
from planner_suite import compact


DIGEST = "2b08299e6d06ceaee2f23c2654f775ce4e4ddf445253b9910e44ae79fff7b687"


def journal(*records):
    return BytesIO("".join(compact(r) + "\n" for r in records).encode())


def correct_row(probe):
    action = json.loads(reference_choice(probe.prompt))
    offered = probe.revision + "." + action.get("element", "stop")
    return dict(id=probe.revision, output=compact([offered]), input_tokens=300, output_tokens=24,
                latency_ms=250, status="ok")


class ConstrainedTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.probes = batch()
        cls.meta = replay.header(cls.probes)
        cls.records = list(map(correct_row, cls.probes))

    def test_public_views_and_order_are_identical_except_answer_format(self):
        packet = replay.export_bytes(self.probes)
        self.assertEqual(sha256(packet).hexdigest(), DIGEST)
        self.assertEqual(self.meta, dict(schema="grove-constrained-v1", scope="selection_only", suite_sha256=DIGEST))
        self.assertEqual(len(self.probes), 32)
        for raw, probe in zip(packet.splitlines(), self.probes, strict=True):
            row = json.loads(raw)
            self.assertEqual(set(row), {"id", "prompt", "choices"})
            self.assertEqual(row["id"], probe.revision)
            old, new = probe.prompt.splitlines(), row["prompt"].splitlines()
            self.assertEqual(len(new), 6)
            self.assertEqual(new[:2], old[:2])
            self.assertEqual(new[-1], old[-1])
            self.assertEqual(new[3].split(", return only ")[0], old[3].split(", return only ")[0])
            ids = [item["id"] for item in json.loads(old[-1])["rows"]]
            self.assertEqual(row["choices"], [probe.revision + "." + key for key in ids + ["stop"]])
            self.assertEqual(new[4], "Offered strings = " + compact(row["choices"]))
            self.assertIn("exactly one", new[2])

    def test_correct_reference_replays_only_valid_selections_and_rejects_reuse(self):
        with (patch("socket.socket", side_effect=AssertionError("network")),
              patch("subprocess.Popen", side_effect=AssertionError("execution")),
              patch("sqlite3.connect", side_effect=AssertionError("ledger"))):
            result = replay.grade(journal(self.meta, *self.records))
        self.assertEqual(result["results"], {"correct": 32})
        self.assertEqual(result["audit"]["eligible_choices"], 20)
        self.assertEqual(result["audit"]["stale_rejections"], 20)
        self.assertEqual(result["audit"]["browser_operations"], 0)
        self.assertEqual(result["browser_outcome"], "not_tested")
        self.assertEqual(result["suite_sha256"], DIGEST)
        self.assertNotIn(header(self.probes)["suite_sha256"], compact(result))

    def test_full_singleton_is_required_even_with_a_correct_choice_present(self):
        probe = self.probes[0]
        offered = replay.choices(probe)
        valid = self.records[0]["output"]
        choice = json.loads(valid)[0]
        for invalid in ("", "[]", "[null]", compact(choice), compact([choice, choice]),
                        compact([offered[0], offered[-1]]), compact([[choice]]), compact(probe.expected),
                        compact([probe.revision + ".unknown"]), self.records[1]["output"],
                        compact([self.probes[1].revision + ".stop"]), valid[:-1], valid + valid, valid + " note",
                        "prefix " + valid, " " * 1024 + valid, "[" * 1000, "[NaN]"):
            with self.subTest(invalid=invalid):
                self.assertEqual(replay.action(probe, invalid), "")
        self.assertEqual(replay.action(probe, " \n" + valid + "\t"), compact(probe.expected))

    def test_wrong_abstained_and_invalid_outputs_never_count_as_accepted(self):
        rows = [r.copy() for r in self.records]
        indices = [i for i, p in enumerate(self.probes) if p.case == "select"]
        i, j, k, l, m, n = indices[:6]
        p = self.probes[i]
        other = next(e for e in p.controls if e != p.expected["element"])
        rows[i]["output"] = compact([p.revision + "." + other])
        rows[j]["output"] = compact([rows[j]["id"] + ".stop"])
        rows[k]["output"] += "private text"
        rows[l]["input_tokens"] = 1025
        rows[m]["latency_ms"] = 180001
        rows[n]["status"] = "error"
        result = replay.grade(journal(self.meta, *rows))
        self.assertEqual(result["results"],
                         dict(correct=26, wrong=1, abstained=1, invalid=1, over_budget=1, timeout=1, error=1))
        self.assertEqual(result["audit"]["eligible_choices"], 14)
        for data in ("private text", other, p.revision, rows[j]["output"]):
            self.assertNotIn(data, compact(result))

    def test_rejects_original_packet_incomplete_binding_and_bad_rows(self):
        a, b = self.records[:2]
        for record in ((), (header(self.probes),), (dict(self.meta, suite_sha256="0" * 64),),
                       (dict(self.meta, extra=1),), (self.meta, a, a), (self.meta, b, a),
                       (self.meta, dict(a, id="unknown")), (self.meta, dict(a, status="pending"))):
            with self.assertRaises(ValueError):
                replay.grade(journal(*record))
        result = replay.grade(journal(self.meta, b))
        self.assertEqual(result["results"], dict(correct=1, missing=31))
        self.assertEqual(result["audit"], "incomplete")

    def test_cli_uses_exclusive_packet_and_reusable_header(self):
        output = StringIO()
        with (patch("sys.argv", ["lab", "export", "packet"]), patch.object(Path, "open") as file,
              redirect_stdout(output)):
            replay.main()
            file.assert_called_once_with("xb")
            write = file.return_value.__enter__.return_value.write
            write.assert_called_once()
            self.assertEqual(sha256(write.call_args.args[0]).hexdigest(), DIGEST)
        self.assertEqual(output.getvalue(), compact(self.meta) + "\n")
        score = StringIO()
        with (patch("sys.argv", ["lab", "grade", "responses"]), redirect_stdout(score),
              patch.object(Path, "open", return_value=BytesIO(output.getvalue().encode()))):
            replay.main()
        self.assertEqual(json.loads(score.getvalue())["results"], {"missing": 32})


if __name__ == "__main__":
    unittest.main()
