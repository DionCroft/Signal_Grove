"""Exercise the serving hooks and the separate one-prompt adapter without models."""
from hashlib import sha256
from itertools import count
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from planner_checkpoint import PROOF
from planner_lab import PINNED, FIXED
from planner_nemotron import compare
from planner_pair_adapter import run_block
from planner_pair_observer import Observer
from planner_selection_pair import blocks
from planner_suite import export_bytes, tag


PROCEDURE = b"synthetic warmup only"
NONCE = tag("observer rehearsal only")


def sample(variant):
    # Only fixtures simulate measured values from the reference.
    ref = json.loads(PROOF.read_bytes())["candidates"][variant]
    measured = {k: tag("synthetic", k) for k in PINNED}
    measured.update(ref)
    measured.update({k: v for k, v in FIXED.items() if k != "schema"})
    measured["served_identity"] = tag("synthetic", variant)
    return measured


class PairObserverTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.halves = blocks(NONCE)

    def setUp(self):
        self.root = Path(self.enterContext(TemporaryDirectory()))
        self.packets = [self.root / "first", self.root / "second"]
        self.digests = []
        for path, half in zip(self.packets, self.halves, strict=True):
            raw = export_bytes(half)
            path.write_bytes(raw)
            self.digests.append(sha256(raw).hexdigest())
        self.clock = count(1, 2_999_999).__next__
        self.observer = self.new_observer()
        self.prompt = self.halves[0][0].prompt
        self.actual = sample("stock")
        self.ids = dict(request_id="private-request", context_id="private-context")
        self.paths = []

    def new_observer(self):
        return Observer(self.root / "observer", packets=self.packets, packet_sha256=self.digests,
                        warmup_sha256=sha256(PROCEDURE).hexdigest(), clock=self.clock)

    def begin(self, n=1):
        self.observer.warmup(n, PROCEDURE, self.actual)
        self.observer.warmup_finished(ok=True)
        self.observer.ready(self.actual)

    @staticmethod
    def rendered(prompt):
        # Only fixtures simulate a serving engine. The fingerprint depends on order.
        return [0, 191232, *sha256(prompt.encode()).digest(), *range(222)]

    def dispatch(self, **changes):
        changes.setdefault("input_ids", self.rendered(changes.get("prompt", self.prompt)))
        args = dict(self.ids, prompt=self.prompt, fresh_context=True, effective=self.actual)
        self.observer.dispatch(**{**args, **changes})

    def finish(self, **changes):
        args = dict(self.ids, output="private synthetic output", status="ok", input_tokens=256,
                    output_tokens=8, attempts=1, fallback=False)
        return self.observer.complete(**{**args, **changes})

    def run_one(self, n, *, change_reply=False, swap=False, failed_before_input=False):
        variant = ("stock", "armin", "armin", "stock")[n - 1]
        part = 0 if n <= 2 else 1
        self.actual = sample(variant)
        self.begin(n)
        serial = count(1)

        def generate(prompt):
            i = next(serial)
            ids = dict(request_id=f"private-request-{n}-{i}", context_id=f"private-context-{n}-{i}")
            tokens = self.rendered(prompt)
            if swap and i == 7:
                tokens[0], tokens[1] = tokens[1], tokens[0]
            if failed_before_input and i == 3:
                tokens = None
            self.dispatch(prompt=prompt, input_ids=tokens, **ids)
            values = dict(output='test only £\n', status="ok", input_tokens=256, output_tokens=8)
            if tokens is None:
                values.update(status="error", output="", input_tokens=0, output_tokens=0)
            if i == 7:
                values.update(output="", status="timeout", output_tokens=0)
            start, end = self.finish(**ids, **values)
            if change_reply and i == 4:
                values["output"] = "adapter saw a different reply"
            return dict(values, started_ns=start, finished_ns=end)

        path = run_block(self.packets[part], self.root / f"answers{n}", sequence=n,
                         packet_sha256=self.digests[part], pins={k: self.actual[k] for k in PINNED},
                         generate=generate)
        self.paths.append(path)
        self.observer.close_block(self.actual)

    def grade(self):
        return compare(self.paths, NONCE, self.observer.observations, self.observer.requests)

    def test_all_blocks_reconcile_with_failures_in_the_denominator(self):
        for n in range(1, 5):
            self.run_one(n)
        self.assertEqual(self.observer.phase, "done")
        report = self.grade()
        self.assertEqual(report["observations"]["verified_requests"], 64)
        self.assertEqual(report["browser_outcome"], "not_tested")
        self.assertEqual(report["input_parity"], "matched")
        self.assertEqual(report["observations"]["observed_inputs"], 64)
        self.assertEqual(report["observations"]["matched_input_pairs"], 32)
        event = json.loads(self.observer.requests.read_bytes().splitlines()[0])
        data = json.dumps(self.rendered(self.prompt), separators=(",", ":")).encode("ascii")
        self.assertEqual(event["input_sha256"], sha256(data).hexdigest())
        self.assertNotIn(event["input_sha256"], json.dumps(report))
        self.assertNotIn("input_ids", event)
        self.assertNotIn(data, self.observer.requests.read_bytes())
        for model in ("A", "B"):
            self.assertEqual(report["results"][model]["timeout"], 2)
            self.assertEqual(sum(report["results"][model].values()), 32)
        raw = self.observer.requests.read_bytes() + self.observer.observations.read_bytes()
        for value in ("private-request", "private-context", "test only", self.prompt[:24], NONCE):
            self.assertNotIn(value.encode(), raw)
        self.assertEqual(self.observer.requests.read_text().count('"fresh_context":true'), 64)

    def test_pre_inference_failure_keeps_both_scores_but_disallows_matched_claim(self):
        for n in range(1, 5):
            self.run_one(n, failed_before_input=n == 3)
        report = self.grade()
        self.assertEqual(report["observations"]["observed_inputs"], 63)
        self.assertEqual(report["observations"]["matched_input_pairs"], 31)
        self.assertEqual(report["input_parity"], "incomplete")
        self.assertIn("rehearsal", report["scope"])
        self.assertEqual(report["results"]["B"]["error"], 1)
        self.assertEqual(report["pairs"], 32)

    def test_same_length_substitution_stops_dispatch_before_inference(self):
        self.run_one(1)
        with self.assertRaises(ValueError):
            self.run_one(2, swap=True)
        self.assertEqual(self.observer.phase, "failed")
        self.assertEqual(len(self.observer.requests.read_bytes().splitlines()), 22)

    def test_distinct_questions_cannot_share_a_rendered_sequence(self):
        self.begin()
        ids = self.rendered(self.prompt)
        self.dispatch(input_ids=ids)
        ids[0] = 1  # A reused caller buffer cannot change what was observed.
        self.finish()
        with self.assertRaises(ValueError):
            self.dispatch(prompt=self.halves[0][1].prompt, input_ids=self.rendered(self.prompt),
                          request_id="next request", context_id="next context")

    def test_invalid_rendered_inputs_poison_observation(self):
        for tokens in ([], "123", [False], [1.0], [-1], [2**31], [[2]], [1] * 1025):
            with self.subTest(tokens=repr(tokens)[:20]):
                self.root = Path(self.enterContext(TemporaryDirectory()))
                self.observer = self.new_observer()
                self.begin()
                with self.assertRaises(ValueError):
                    self.dispatch(input_ids=tokens)
                self.assertEqual(self.observer.phase, "failed")

    def test_missing_or_inconsistent_tokens_even_on_failure(self):
        for tokens, changes in ((None, {}), (None, dict(input_tokens=0, status="error")),
                                ([0], dict(status="timeout")), ([1], {})):
            with self.subTest(tokens=tokens, changes=changes):
                self.root = Path(self.enterContext(TemporaryDirectory()))
                self.observer = self.new_observer()
                self.begin()
                self.dispatch(input_ids=tokens)
                with self.assertRaises(ValueError):
                    self.finish(**changes)
                self.assertEqual(self.observer.requests.read_bytes(), b"")

    def test_extra_call_after_final_block_invalidates_evidence(self):
        for n in range(1, 5):
            self.run_one(n)
        self.assertEqual(self.observer.phase, "done")
        with self.assertRaises(ValueError):
            self.dispatch()
        self.assertEqual(self.observer.phase, "failed")
        with self.assertRaises(ValueError):
            self.grade()

    def test_observer_seals_independently_of_adapter(self):
        for n in range(1, 5):
            self.run_one(n, change_reply=n == 3)
        third = json.loads(self.observer.observations.read_bytes().splitlines()[2])
        self.assertNotEqual(third["result_sha256"], sha256(self.paths[2].read_bytes()).hexdigest())
        with self.assertRaises(ValueError):
            self.grade()

    def test_warmup_must_match_and_finish(self):
        with self.assertRaises(ValueError):
            self.observer.warmup(1, b"another procedure", self.actual)
        with self.assertRaises(ValueError):
            self.begin()
        self.assertEqual(json.loads(self.observer.observations.read_bytes()), {"invalidated": True})

    def test_no_scoring_after_failed_warmup(self):
        self.observer.warmup(1, PROCEDURE, self.actual)
        with self.assertRaises(ValueError):
            self.observer.warmup_finished(ok=False)
        with self.assertRaises(ValueError):
            self.dispatch()

    def test_no_block_sample_before_warmup_finishes(self):
        self.observer.warmup(1, PROCEDURE, self.actual)
        with self.assertRaises(ValueError):
            self.observer.ready(self.actual)

    def test_wrong_model_rejected_before_warmup(self):
        with self.assertRaises(ValueError):
            self.observer.warmup(1, PROCEDURE, sample("armin"))

    def test_cannot_fill_in_missing_runtime_measurement(self):
        del self.actual["runtime"]
        with self.assertRaises(ValueError):
            self.begin()

    def test_different_conditions_between_candidates(self):
        self.run_one(1)
        self.actual = dict(sample("armin"), sampling=tag("another sampler"))
        with self.assertRaises(ValueError):
            self.begin(2)

    def test_identity_shift_during_scoring(self):
        self.begin()
        with self.assertRaises(ValueError):
            self.dispatch(effective=dict(self.actual, runtime=tag("changed")))
        self.assertEqual(self.observer.requests.read_bytes(), b"")

    def test_reused_identifier_even_across_blocks(self):
        self.run_one(1)
        self.actual = sample("armin")
        self.begin(2)
        with self.assertRaises(ValueError):
            self.dispatch(context_id="private-context-1-2")

    def test_misordered_prompt(self):
        self.begin()
        with self.assertRaises(ValueError):
            self.dispatch(prompt=self.halves[0][1].prompt)

    def test_overlapping_dispatch_cannot_be_scored(self):
        self.begin()
        self.dispatch()
        with self.assertRaises(ValueError):
            self.dispatch()
        with self.assertRaises(ValueError):
            self.finish()

    def test_unobserved_freshness(self):
        self.begin()
        with self.assertRaises(ValueError):
            self.dispatch(fresh_context=None)

    def test_attempts_fallback_and_crossed_results(self):
        for changes in (dict(attempts=2), dict(attempts=True), dict(fallback=True),
                        dict(request_id="unrelated"), dict(context_id="other"), dict(input_tokens=0)):
            with self.subTest(changes=changes):
                self.root = Path(self.enterContext(TemporaryDirectory()))
                self.observer = self.new_observer()
                self.begin()
                self.dispatch()
                with self.assertRaises(ValueError):
                    self.finish(**changes)
                self.assertEqual(self.observer.requests.read_bytes(), b"")

    def test_no_completion_after_incomplete_block(self):
        self.begin()
        self.dispatch()
        self.finish()
        with self.assertRaises(ValueError):
            self.observer.close_block(self.actual)
        self.assertEqual(len(self.observer.requests.read_bytes().splitlines()), 1)
        self.assertEqual(json.loads(self.observer.observations.read_bytes()), {"invalidated": True})


if __name__ == "__main__":
    unittest.main()
