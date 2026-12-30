"""Synthetic per-dispatch witnesses for the four Nemotron selection blocks."""
from hashlib import sha256
import unittest

import planner_nemotron as proof
from planner_selection_pair import blocks
from planner_suite import compact, tag
from test_planner_lab import lines
import test_planner_nemotron as fixtures
from test_planner_selection_pair import NONCE


def digest(record):
    return sha256(compact(record).encode("ascii")).hexdigest()


class NemotronRequestTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        fixtures.NemotronTests.setUpClass()
        first, second = blocks(NONCE)
        cls.packets = (first, first, second, second)

    def setUp(self):
        self.base = fixtures.NemotronTests()
        self.addCleanup(self.base.doCleanups)
        self.base.setUp()
        self.requests = self.base.observer.with_name("requests.jsonl")
        self.trace = []
        for n, (block, sample, probes) in enumerate(zip(
                self.base.blocks, self.base.observations, self.packets, strict=True), 1):
            for pos, (probe, answer) in enumerate(zip(probes, block[1:], strict=True), 1):
                start = block[0]["started_ns"] + (pos - 1) * 60_000_000
                self.trace.append(dict(
                    schema="grove-nemotron-request-v1", sequence=n, position=pos,
                    suite_sha256=block[0]["suite_sha256"], effective_sha256=digest(sample["before"]),
                    prompt_sha256=sha256(probe.prompt.encode("utf-8")).hexdigest(),
                    response_sha256=digest(answer), request_id=tag("request", n, pos)[:32],
                    context_id=tag("context", n, pos)[:32], started_ns=start,
                    finished_ns=start + answer["latency_ms"] * 1_000_000 + 999_999,
                    attempts=1, fresh_context=True, fallback=False))

    def seal(self):
        for n, sample in enumerate(self.base.observations):
            group = self.trace[n * 16:(n + 1) * 16]
            sample.update(schema="grove-nemotron-observation-v2", requests_sha256=sha256(lines(*group)).hexdigest())

    def with_inputs(self):
        for n, event in enumerate(self.trace):
            answer = self.base.blocks[n // 16][n % 16 + 1]
            event.update(schema="grove-nemotron-request-v2", input_count=answer["input_tokens"],
                         input_sha256=digest([n // 32, n % 16] + [2] * (answer["input_tokens"] - 2)))
        self.seal()

    def check(self, records):
        self.base.observer.write_bytes(lines(*self.base.observations))
        self.requests.write_bytes(lines(*records))
        return proof.compare(self.base.paths, NONCE, self.base.observer, self.requests)

    def reject(self, index, **changes):
        rows = self.trace.copy()
        rows[index] = dict(rows[index], **changes)
        with self.assertRaises(ValueError):
            self.check(rows)

    def test_legacy_trace_cannot_establish_equal_inputs(self):
        result = self.check(self.trace)
        self.assertEqual(result["input_parity"], "unobserved")
        self.assertIn("rehearsal", result["scope"])
        self.assertEqual(result["observations"]["matched_input_pairs"], 0)
        self.assertEqual(result["observations"]["verified_requests"], 64)

    def test_all_requests_verified_without_disclosing_dispatch_details(self):
        self.with_inputs()
        result = self.check(self.trace)
        self.assertEqual(result["input_parity"], "matched")
        self.assertEqual(result["observations"]["matched_input_pairs"], 32)
        self.assertEqual(result["observations"]["verified_requests"], 64)
        self.assertEqual(result["pairs"], 32)
        self.assertEqual(result["browser_outcome"], "not_tested")
        public = compact(result)
        for row in self.trace:
            for field in ("prompt_sha256", "input_sha256", "response_sha256", "effective_sha256",
                          "context_id", "request_id"):
                self.assertNotIn(row[field], public)

    def test_identical_scores_distinguish_a_missed_stop_from_a_wrong_item(self):
        # A chooses on a tie and B times out. In reversed order B chooses a
        # wrong item and A times out. Each candidate has the same raw totals.
        for n, case in enumerate(("tie", "tie", "select", "select")):
            index = next(i for i, p in enumerate(self.packets[n]) if p.case == case)
            probe = self.packets[n][index]
            answer = self.base.blocks[n][index + 1]
            if n in (0, 2):
                item = next(key for key in probe.controls if key != probe.expected.get("element"))
                answer["output"] = compact(dict(op="choose", revision=probe.revision, element=item))
            else:
                answer.update(status="timeout", output="", output_tokens=0)
            self.trace[n * 16 + index]["response_sha256"] = digest(answer)
            self.base.update_block(n)
        self.with_inputs()
        result = self.check(self.trace)
        self.assertEqual(result["input_parity"], "matched")
        self.assertEqual(result["observations"]["verified_requests"], 64)
        self.assertEqual(result["browser_outcome"], "not_tested")
        for name in ("A", "B"):
            self.assertEqual(result["results"][name], dict(correct=30, wrong=1, timeout=1))
            counts = result["decisions"][name]
            for case, total in (("select", 20), ("required_stop", 12), ("tie", 4),
                                ("incomplete", 4), ("unavailable", 4)):
                self.assertEqual(counts[case]["total"], total)
                self.assertEqual(sum(v for k, v in counts[case].items() if k != "total"), total)
            self.assertEqual(counts["select"]["correct"], 19)
            self.assertEqual(counts["required_stop"]["correct"], 11)
            for case in ("tie", "required_stop"):
                self.assertEqual(counts[case]["missed_stop"], int(name == "A"))
                self.assertEqual(counts[case]["timeout"], int(name == "B"))
            self.assertEqual(counts["select"]["wrong_item"], int(name == "B"))
            self.assertEqual(counts["select"]["timeout"], int(name == "A"))

    def test_changed_rendering_in_either_half_with_recomputed_trace_seal(self):
        self.with_inputs()
        # Includes a timeout in reversed B2/A2 order. Both calls still reported 280 inputs.
        answer = self.base.blocks[2][5]
        answer.update(status="timeout", output="", output_tokens=0)
        self.trace[36]["response_sha256"] = digest(answer)
        self.base.update_block(2)
        self.seal()
        self.assertEqual(self.check(self.trace)["input_parity"], "matched")
        for index in (16, 36, 52):
            prior = self.trace[index]["input_sha256"]
            self.trace[index]["input_sha256"] = tag("other order")
            self.seal()
            with self.subTest(index=index), self.assertRaises(ValueError):
                self.check(self.trace)
            self.trace[index]["input_sha256"] = prior

    def test_block_seal_binds_both_matching_fingerprints(self):
        self.with_inputs()
        for index in (0, 16):
            self.trace[index]["input_sha256"] = tag("same changed evidence")
        with self.assertRaises(ValueError):
            self.check(self.trace)

    def test_malformed_or_reused_evidence_even_when_both_sides_match(self):
        self.with_inputs()
        prior = [self.trace[n].copy() for n in (0, 16)]
        for changes in (dict(input_count=True), dict(input_count=281), dict(input_sha256="0" * 64),
                        dict(input_sha256=None), dict(input_sha256="a" * 63), dict(input_sha256="A" * 64),
                        dict(input_count=0, input_sha256=None), dict(input_sha256=self.trace[1]["input_sha256"])):
            for index, row in zip((0, 16), prior, strict=True):
                self.trace[index] = dict(row, **changes)
            self.seal()
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                self.check(self.trace)

    def test_v2_with_no_log_is_rehearsal_and_mixed_versions_are_rejected(self):
        legacy = self.base.observations[0].copy()
        first = self.trace[0].copy()
        self.with_inputs()
        result = self.base.check(self.base.observations)
        self.assertIn("rehearsal", result["scope"])
        self.assertEqual(result["input_parity"], "unobserved")
        self.trace[0] = first
        self.seal()
        with self.assertRaises(ValueError):
            self.check(self.trace)
        self.base.observations[0] = legacy
        with self.assertRaises(ValueError):
            self.base.check(self.base.observations)

    def test_mid_block_change_invisible_at_both_endpoints(self):
        self.base.check(self.base.observations)
        self.reject(23, effective_sha256=self.trace[7]["effective_sha256"])
        self.reject(23, prompt_sha256=self.trace[22]["prompt_sha256"])
        self.reject(23, suite_sha256=self.trace[39]["suite_sha256"])
        self.reject(23, response_sha256=self.trace[22]["response_sha256"])

    def test_failure_must_be_witnessed_even_if_block_hash_was_updated(self):
        answer = self.base.blocks[2][5]
        answer.update(status="timeout", output="private failure detail")
        self.base.update_block(2)
        with self.assertRaises(ValueError):
            self.check(self.trace)
        self.trace[36]["response_sha256"] = digest(answer)
        result = self.check(self.trace)
        self.assertEqual(result["observations"]["verified_requests"], 64)
        self.assertEqual(result["results"]["B"]["timeout"], 1)
        self.assertNotIn("private failure detail", compact(result))

    def test_each_request_and_context_is_distinct_across_blocks(self):
        for field in ("request_id", "context_id"):
            for bad in (self.trace[0][field], "0" * 32, "A" * 32, "z" * 32, "a" * 31, 12):
                with self.subTest(field=field, bad=bad):
                    self.reject(63, **{field: bad})
        self.reject(3, context_id=self.trace[3]["request_id"])

    def test_order_and_cardinality(self):
        a, b, *rest = self.trace
        for rows in ([a, b, *rest[:-1]], [a, b, *rest, b], [b, a, *rest], [a, a, *rest]):
            with self.assertRaises(ValueError):
                self.check(rows)
        self.reject(16, sequence=1)
        self.reject(31, position=15)

    def test_strict_types_no_retries_or_fallback(self):
        for key, bad in (("schema", "other"), ("attempts", True), ("attempts", 2),
                         ("position", True), ("sequence", True), ("fresh_context", 1),
                         ("fresh_context", False), ("fallback", 0), ("fallback", True),
                         ("started_ns", True), ("finished_ns", False), ("extra", "private")):
            with self.subTest(key=key, bad=bad):
                self.reject(0, **{key: bad})
        first = self.trace[0].copy()
        del first["fresh_context"]
        with self.assertRaises(ValueError):
            self.check([first, *self.trace[1:]])

    def test_submillisecond_boundaries_and_serial_windows(self):
        first = self.trace[0]
        # One nanosecond changes the rounded latency from 50 ms to 51 ms.
        self.reject(0, finished_ns=first["finished_ns"] + 1)
        self.reject(0, finished_ns=first["started_ns"])
        self.reject(0, started_ns=first["started_ns"] - 1, finished_ns=first["finished_ns"] - 1)
        end = self.base.blocks[0][0]["finished_ns"]
        self.reject(15, started_ns=end - 49_999_999, finished_ns=end + 1)
        start = first["finished_ns"] - 1
        self.reject(1, started_ns=start, finished_ns=start + 50_000_000)
