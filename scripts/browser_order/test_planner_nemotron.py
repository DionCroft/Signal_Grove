"""Synthetic observations and adapter files. Never load weights or contact a model."""
from copy import deepcopy
from hashlib import sha256
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from planner_checkpoint import PROOF
from planner_lab import FIXED, PINNED
import planner_nemotron as proof
from planner_selection_pair import blocks, compare
from planner_suite import compact, tag
from test_planner_lab import lines
from test_planner_selection_pair import NONCE, recordings


class NemotronTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.candidates = json.loads(PROOF.read_bytes())["candidates"]
        cls.baseline = recordings(blocks(NONCE))
        for block, model in zip(cls.baseline, ("stock", "armin", "armin", "stock"), strict=True):
            for key in ("weights", "tokenizer", "template", "quantization"):
                block[0][key] = cls.candidates[model][key]

    def setUp(self):
        scratch = TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        directory = Path(scratch.name)
        self.paths = [directory / name for name in ("a1", "b1", "b2", "a2")]
        self.observer = directory / "observations.jsonl"
        self.blocks = deepcopy(self.baseline)
        self.observations = []
        for i, (path, block, name) in enumerate(zip(
                self.paths, self.blocks, ("stock", "armin", "armin", "stock"), strict=True), 1):
            data = lines(*block)
            path.write_bytes(data)
            header = block[0]
            pins = dict(self.candidates[name])
            pins.update({k: header[k] for k in PINNED | (set(FIXED) - {"schema"})})
            start = header["started_ns"]
            self.observations.append(dict(
                schema="grove-nemotron-observation-v1", sequence=i, result_sha256=sha256(data).hexdigest(),
                suite_sha256=header["suite_sha256"], warmup_sha256=tag("identical procedure"), warmup_ok=True,
                warmup_started_ns=start-500, warmup_finished_ns=start-300, before_ns=start-100,
                after_ns=header["finished_ns"]+100, before=pins, after=pins.copy()))

    def check(self, observations):
        self.observer.write_bytes(lines(*observations))
        return proof.compare(self.paths, NONCE, self.observer)

    def update_block(self, index):
        data = lines(*self.blocks[index])
        self.paths[index].write_bytes(data)
        self.observations[index]["result_sha256"] = sha256(data).hexdigest()

    def test_scores_once_with_no_private_evidence_in_result(self):
        expected = compare(self.paths, NONCE)
        opened = []
        original = Path.open

        def track(path, *args, **kwargs):
            if path in self.paths:
                opened.append(path)
            return original(path, *args, **kwargs)

        with (patch.object(Path, "open", track), patch("socket.socket", side_effect=AssertionError("network")),
              patch("subprocess.Popen", side_effect=AssertionError("process"))):
            result = self.check(self.observations)
        self.assertEqual(opened, self.paths)
        self.assertEqual(result["pairs"], 32)
        self.assertEqual(result["results"], expected["results"])
        self.assertEqual(result["observations"]["blocks"], 4)
        for private in (NONCE, self.observations[0]["result_sha256"], self.blocks[1][0]["served_identity"],
                        self.blocks[0][1]["id"], self.observations[0]["warmup_sha256"]):
            self.assertNotIn(private, compact(result))

    def test_consistent_but_swapped_model_pins_or_shared_wrong_template(self):
        for key in ("weights", "template"):
            for i, block in enumerate(self.blocks):
                other = "armin" if i in (0, 3) else "stock"
                value = self.candidates[other][key] if key == "weights" else tag("wrong template")
                block[0][key] = value
                for sample in ("before", "after"):
                    self.observations[i][sample][key] = value
                self.update_block(i)
            self.assertEqual(compare(self.paths, NONCE)["pairs"], 32)
            with self.subTest(key=key), self.assertRaises(ValueError):
                self.check(self.observations)
            self.blocks = deepcopy(self.baseline)
            for i, block in enumerate(self.blocks):
                for sample in ("before", "after"):
                    self.observations[i][sample][key] = block[0][key]
                self.update_block(i)

    def test_sample_must_match_expected_settings_and_measured_files(self):
        for sample in ("before", "after"):
            for key in (*PINNED, "config", "index", "generation", "revision", "repository", "weight_bytes",
                        "tool_parser", "context", "input_limit", "output_limit", "independent_contexts"):
                rows = deepcopy(self.observations)
                rows[2][sample][key] = 1 if key == "independent_contexts" else tag("drift")
                with self.subTest(sample=sample, key=key), self.assertRaises(ValueError):
                    self.check(rows)

    def test_missing_mixed_overlapping_or_unwarmed_observations(self):
        a, b, c, d = self.observations
        for rows in ([a, b, c], [a, b, c, d, d], [a, c, b, d], [a, b, b, d]):
            with self.assertRaises(ValueError):
                self.check(rows)
        for key, bad in (("suite_sha256", c["suite_sha256"]), ("result_sha256", a["result_sha256"]),
                         ("warmup_ok", 1), ("warmup_ok", False), ("warmup_sha256", tag("different")),
                         ("warmup_started_ns", a["after_ns"] - 1), ("warmup_finished_ns", b["before_ns"] + 1),
                         ("before_ns", self.blocks[1][0]["started_ns"] + 1),
                         ("after_ns", self.blocks[1][0]["finished_ns"] - 1),
                         ("sequence", True), ("extra", "unexpected")):
            with self.subTest(key=key), self.assertRaises(ValueError):
                self.check([a, dict(b, **{key: bad}), c, d])

    def test_raw_bytes_bound_and_original_pair_policy_still_applies(self):
        self.paths[0].write_bytes(lines(*self.blocks[0]).replace(b"\n", b"\r\n"))
        self.assertEqual(compare(self.paths, NONCE)["pairs"], 32)
        with self.assertRaises(ValueError):
            self.check(self.observations)
        self.blocks[0][1]["input_tokens"] += 1
        self.update_block(0)
        with self.assertRaises(ValueError):
            self.check(self.observations)
        self.blocks[0][1]["input_tokens"] -= 1
        self.blocks[0][0]["fallback"] = True
        for sample in ("before", "after"):
            self.observations[0][sample]["fallback"] = True
        self.update_block(0)
        with self.assertRaises(ValueError):
            self.check(self.observations)

    def test_duplicate_observer_field_and_oversized_block(self):
        self.observer.write_bytes(lines(*self.observations).replace(b'{"after":', b'{"sequence":1,"after":', 1))
        with self.assertRaises(ValueError):
            proof.compare(self.paths, NONCE, self.observer)
        self.paths[3].write_bytes(b"x" * 140000)
        with self.assertRaises(ValueError):
            self.check(self.observations)


if __name__ == "__main__":
    unittest.main()
