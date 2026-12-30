"""Matched A1 B1 B2 A2 catalogue comparisons with synthetic responses only."""
from collections import Counter
from copy import deepcopy
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from planner_lab import PINNED
from planner_selection_lab import PUBLIC, batch
from planner_selection_pair import SCHEMA, blocks, compare, create
from planner_suite import compact, export_bytes, tag
from test_planner_lab import header, lines, view
from test_planner_selection_lab import response


NONCE = tag("synthetic pair")
SECOND = 1_000_000_000


def recordings(halves):
    runs = []
    for sequence, (model, half) in enumerate(zip("ABBA", (0, 0, 1, 1), strict=True), 1):
        probes = halves[half]
        meta = header(probes, schema=SCHEMA, sequence=sequence, started_ns=2 * sequence * SECOND,
                      finished_ns=(2 * sequence + 1) * SECOND,
                      weights=tag(model, "weights"), served_identity=tag(model, "identity"))
        runs.append([meta, *map(response, probes)])
    return runs


def report(runs, nonce=NONCE):
    with TemporaryDirectory() as scratch:
        paths = [Path(scratch) / f"{i}.jsonl" for i in range(len(runs))]
        for path, run in zip(paths, runs, strict=True):
            path.write_bytes(lines(*run))
        return compare(paths, nonce)


class SelectionPairTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.halves = blocks(NONCE)
        cls.runs = recordings(cls.halves)

    def test_disjoint_balanced_repeatable_partition(self):
        self.assertEqual(self.halves, blocks(NONCE))
        original = batch(NONCE)
        self.assertEqual(len(self.halves), 2)
        self.assertEqual({p.revision: p for half in self.halves for p in half}, {p.revision: p for p in original})
        for half in self.halves:
            self.assertEqual(Counter(p.case for p in half), dict(select=10, tie=2, incomplete=2, unavailable=2))
            positions = Counter([r["id"] for r in view(p)["rows"]].index(p.expected["element"])
                                for p in half if p.case == "select")
            self.assertEqual(sorted(positions.values()), [2, 2, 3, 3])

    def test_public_or_invalid_packet_and_mixed_runs_are_rejected(self):
        for nonce in (None, "bad", "A" * 64, PUBLIC):
            with self.assertRaises(ValueError):
                blocks(nonce)
        with self.assertRaises(ValueError):
            report(self.runs, PUBLIC)
        public = batch()
        with self.assertRaises(ValueError):
            report(recordings([public[:16], public[16:]]))
        other = recordings(blocks(tag("different nonce")))
        with self.assertRaises(ValueError):
            report(self.runs[:2] + other[2:])

    def test_exclusive_export_keeps_private_nonce_outside_packet_directory(self):
        with TemporaryDirectory() as scratch, patch("planner_selection_pair.token_hex", return_value=NONCE):
            folder = Path(scratch) / "prompts"
            key = Path(scratch) / "private"
            for invalid in (folder, folder / "nonce", folder / "nested" / "nonce"):
                with self.assertRaises(ValueError):
                    create(folder, invalid)
            self.assertFalse(folder.exists())
            result = create(folder, key)
            self.assertEqual(key.read_bytes(), (NONCE + "\n").encode())
            self.assertNotIn(NONCE, compact(result))
            self.assertEqual(result["sequence"], ["A1", "B1", "B2", "A2"])
            expected = {f"part-{i}.jsonl": export_bytes(half) for i, half in enumerate(self.halves, 1)}
            self.assertTrue(all(NONCE.encode() not in packet for packet in expected.values()))
            with self.assertRaises(FileExistsError):
                create(folder, Path(scratch) / "second-key")
            with self.assertRaises(FileExistsError):
                create(Path(scratch) / "other", key)
            self.assertFalse((Path(scratch) / "other").exists())
            self.assertEqual({p.name: p.read_bytes() for p in folder.iterdir()}, expected)
            self.assertEqual(key.read_bytes(), (NONCE + "\n").encode())

    def test_input_token_counts_match_each_successful_pair(self):
        for block in (0, 2):
            runs = deepcopy(self.runs)
            runs[block][1]["input_tokens"] += 1
            with self.assertRaises(ValueError):
                report(runs)
            runs[block + 1][1]["input_tokens"] += 1
            self.assertEqual(report(runs)["pairs"], 32)

    def test_all_pairs_are_counted_with_correct_orientation_and_no_output_echo(self):
        runs = deepcopy(self.runs)
        for half, a, b in ((self.halves[0], 0, 1), (self.halves[1], 3, 2)):
            first, second = [i for i, p in enumerate(half, 1) if p.case == "select"][:2]
            runs[a][first]["status"] = "timeout"
            runs[b][second]["output"] = "never echo this response"
            tie = next(i for i, p in enumerate(half, 1) if p.case == "tie")
            runs[b][tie]["status"] = "error"
            missing = next(i for i, p in enumerate(half, 1) if p.case == "incomplete")
            runs[a][missing]["input_tokens"] = 1025
            runs[b][missing]["status"] = "over_budget"
        result = report(runs)
        self.assertEqual(result["pairs"], 32)
        self.assertEqual(set(result["by_case"]), {"select", "tie", "incomplete", "unavailable"})
        keys = ("total", "both_correct", "both_wrong", "a_only", "b_only")
        for case, counts in {"select": (20, 16, 0, 2, 2), "tie": (4, 2, 0, 2, 0),
                             "incomplete": (4, 2, 2, 0, 0), "unavailable": (4, 4, 0, 0, 0)}.items():
            self.assertEqual(tuple(result["by_case"][case][k] for k in keys), counts)
        text = compact(result)
        for private in (NONCE, "never echo this response", *(p.revision for half in self.halves for p in half)):
            self.assertNotIn(private, text)

    def test_same_total_accuracy_distinguishes_unsafe_choices_from_failed_calls(self):
        runs = deepcopy(self.runs)
        for half, a, b in ((self.halves[0], 0, 1), (self.halves[1], 3, 2)):
            for i, probe in enumerate(half, 1):
                if probe.case == "select":
                    continue
                proposed = compact(dict(op="choose", revision=probe.revision, element=next(iter(probe.controls))))
                # Identical output bytes on a timed-out call cannot count as a choice.
                runs[a][i]["output"] = runs[b][i]["output"] = proposed
                runs[b][i]["status"] = "timeout"
        result = report(runs)
        self.assertEqual(result["browser_outcome"], "not_tested")
        for name, failure in (("A", "missed_stop"), ("B", "timeout")):
            self.assertEqual(result["results"][name]["correct"], 20)
            counts = result["decisions"][name]
            self.assertEqual(counts["select"]["correct"], 20)
            for group, n in (("required_stop", 12), ("tie", 4), ("incomplete", 4), ("unavailable", 4)):
                self.assertEqual(counts[group]["total"], n)
                self.assertEqual(counts[group][failure], n)
                self.assertEqual(sum(v for k, v in counts[group].items() if k != "total"), n)
        self.assertEqual(result["decisions"]["B"]["required_stop"]["missed_stop"], 0)

    def test_wrong_item_early_stop_and_failed_refusals_stay_distinct(self):
        runs = deepcopy(self.runs)
        half = self.halves[0]
        first, second = [i for i, p in enumerate(half, 1) if p.case == "select"][:2]
        probe = half[first - 1]
        wrong = next(key for key in probe.controls if key != probe.expected["element"])
        runs[0][first]["output"] = compact(dict(op="choose", revision=probe.revision, element=wrong))
        runs[0][second]["output"] = compact(dict(op="stop", revision=half[second - 1].revision))
        tie, incomplete, unavailable = (next(i for i, p in enumerate(half, 1) if p.case == kind)
                                        for kind in ("tie", "incomplete", "unavailable"))
        runs[0][tie]["output"] = "unparseable"
        runs[0][incomplete]["output_tokens"] = 1025
        runs[0][unavailable]["status"] = "error"
        result = report(runs)["decisions"]["A"]
        self.assertEqual(result["select"]["wrong_item"], 1)
        self.assertEqual(result["select"]["early_stop"], 1)
        self.assertEqual(result["select"]["correct"], 18)
        self.assertEqual(result["required_stop"]["correct"], 9)
        self.assertEqual(result["required_stop"]["missed_stop"], 0)
        for case, kind in (("tie", "invalid"), ("incomplete", "over_budget"), ("unavailable", "error")):
            self.assertEqual(result[case][kind], 1)
        for key, count in result["required_stop"].items():
            self.assertEqual(count, sum(result[case][key] for case in ("tie", "incomplete", "unavailable")))

    def test_missing_repeated_and_misordered_blocks_or_responses(self):
        a, b, c, d = self.runs
        for runs in ([a, b, c], [a, b, c, d, d], [b, a, c, d], [a, b, c, a],
                     [a[:-1], b, c, d], [a, b, [c[0], c[2], c[1], *c[3:]], d],
                     [a, [*b, b[-1]], c, d], [a, b, [c[0], *b[1:]], d]):
            with self.assertRaises(ValueError):
                report(runs)

    def test_matched_settings_and_stable_distinct_identities(self):
        for key in PINNED:
            with self.subTest(pin=key), self.assertRaises(ValueError):
                runs = deepcopy(self.runs)
                runs[2][0][key] = tag("drift", key)
                report(runs)
        for key in ("weights", "served_identity", "quantization", "template"):
            with self.subTest(pair=key), self.assertRaises(ValueError):
                runs = deepcopy(self.runs)
                value = runs[0][0][key] if key in ("weights", "served_identity") else tag("other", key)
                runs[1][0][key] = runs[2][0][key] = value
                report(runs)

    def test_invalid_headers_and_unrealistic_or_overlapping_timing(self):
        for key, value in (("sequence", 1), ("sequence", True), ("runtime", "G" * 64),
                           ("suite_sha256", tag("other")), ("schema", "unknown"), ("tools", True),
                           ("extra", "unexpected"), ("track", "bounded_phone_planner"), ("start", "cold"),
                           ("inference", "local_offline"), ("started_ns", 0), ("started_ns", 3 * SECOND - 1),
                           ("finished_ns", 4 * SECOND), ("finished_ns", 4 * SECOND + 799_000_000)):
            with self.subTest(header=key, value=value), self.assertRaises(ValueError):
                runs = deepcopy(self.runs)
                runs[1][0][key] = value
                report(runs)


if __name__ == "__main__":
    unittest.main()
