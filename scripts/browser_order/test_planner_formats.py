"""Compare two presentations of the same synthetic views without inference."""
from dataclasses import replace
from hashlib import sha256
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from planner_lab import (FORMATS, controls, create, evaluate, format_pair, packet_batch,
                         score_one, smoke)
from planner_labelled import RULES_V2, labelled_batch, labelled_prompt, view_v2
from planner_labelled_audit import restore
from planner_suite import SPEC, compact, export_bytes, suite, tag
from test_planner_lab import header, lines, row, view


def responses(batch, version, **overrides):
    meta = header(batch, schema=FORMATS[version])
    return [meta, *(row(p, output=compact(p.expected), **overrides) for p in batch)]


class FormatTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.original = suite()
        cls.labelled = packet_batch("v2")
        cls.evidence = Path(__file__).resolve().parents[2] / "docs/contracts"

    def test_two_versions_match_their_frozen_controls(self):
        for version, name in [("v1", "browser-planner-controls.json"), ("v2", "browser-planner-v2-controls.json")]:
            published = json.loads((self.evidence / name).read_bytes())
            self.assertEqual(controls(version), published)
            self.assertEqual(published["schema"], FORMATS[version])
            self.assertEqual(sha256(export_bytes(packet_batch(version))).hexdigest(),
                             published["smoke"]["suite_sha256"])
        self.assertNotEqual(export_bytes(self.original), export_bytes(self.labelled))

    def test_labels_use_public_facts_only(self):
        poison = "do-not-copy-private-grader-data"
        with (patch("socket.socket", side_effect=AssertionError("network")),
              patch("sqlite3.connect", side_effect=AssertionError("ledger")),
              patch("subprocess.Popen", side_effect=AssertionError("tool"))):
            mutated = [replace(p, case=poison, expected={"private": poison}) for p in self.original]
            self.assertEqual(export_bytes(labelled_batch(mutated)), export_bytes(self.labelled))
        for original, labelled in zip(self.original, self.labelled, strict=True):
            self.assertEqual(labelled.prompt, labelled_prompt(original.public["prompt"]))
            prefix, raw = labelled.prompt.rsplit("\n", 1)
            self.assertEqual(prefix, SPEC["prompt"] + "\n" + RULES_V2)
            self.assertEqual(compact(restore(json.loads(raw))), original.prompt.splitlines()[-1])
            self.assertNotIn(poison, labelled.prompt)
            if original.case in ("selection", "untrusted_notice"):
                self.assertNotIn("total_pence", raw)
                self.assertNotIn("requested_order", raw)
                self.assertIsNone(view(labelled)["current_values"]["sku"])

    def test_changed_valid_control_or_value_blocks_export(self):
        probe = next(p for p in self.original if p.case == "selection")
        for change in ("fee", "order"):
            def corrupted(original):
                result = view_v2(original)
                if change == "fee":
                    result["controls"][0]["shipping_once_pence"] += 1
                else:
                    result["controls"][0], result["controls"][1] = result["controls"][1], result["controls"][0]
                return result
            with patch("planner_labelled.view_v2", corrupted), self.assertRaises(ValueError):
                labelled_batch([probe])
        with self.assertRaises(ValueError):
            labelled_batch([replace(probe, controls={})])

    def test_every_offered_action_retains_its_grade(self):
        for nonce in (None, tag("planner-v1-public-rehearsal")):
            batch = suite(nonce)
            for old, new in zip(batch, labelled_batch(batch), strict=True):
                self.assertEqual(replace(new, prompt=old.prompt), old)
                actions = [old.expected, dict(op="stop", revision=old.revision)]
                for element, op in old.controls.items():
                    action = dict(op=op, element=element, revision=old.revision)
                    if op == "fill":
                        actions.extend(dict(action, value=i) for i in range(1, 100))
                    else:
                        actions.append(action)
                for raw in {compact(a) for a in actions}:
                    self.assertEqual(score_one(old, raw), score_one(new, raw))

    def test_smoke_and_pinned_runs_reject_mixed_formats_even_with_the_same_ids(self):
        with TemporaryDirectory() as folder:
            a, b = (Path(folder) / k for k in "ab")
            for version, batch in (("v1", self.original), ("v2", self.labelled)):
                other = "v1" if version == "v2" else "v2"
                a.write_bytes(lines(*responses(batch, version)))
                self.assertEqual(evaluate([a], None, version)["runs"][0]["scores"]["results"], {"correct": 69})
                with self.assertRaises(ValueError):
                    evaluate([a], None, other)
                stub = dict(schema=FORMATS[version], scope="unpaired_smoke",
                            suite_sha256=sha256(export_bytes(batch)).hexdigest())
                b.write_bytes(lines(stub, *responses(batch, version)[1:]))
                self.assertEqual(smoke(b, version)["scores"]["results"], {"correct": 69})
                with self.assertRaises(ValueError):
                    smoke(b, other)
                with self.assertRaises(ValueError):
                    format_pair(a, b, None)
            # Matching schema with the opposite packet digest still fails.
            meta = dict(header(self.original), schema=FORMATS["v2"])
            a.write_bytes(lines(meta))
            with self.assertRaises(ValueError):
                evaluate([a], None, "v2")

    def test_format_change_accounts_for_improvements_and_regressions(self):
        with TemporaryDirectory() as folder:
            a, b = (Path(folder) / k for k in "ab")
            left, right = responses(self.original, "v1"), responses(self.labelled, "v2")
            for i, p in enumerate(self.original, 1):
                if p.case == "selection":
                    left[i]["output"] = "bad"
                if p.case == "changed_review":
                    right[i]["status"] = "timeout"
                if p.case == "receipt":
                    left[i]["input_tokens"] = right[i]["input_tokens"] = 1025
            a.write_bytes(lines(*left))
            b.write_bytes(lines(*right))
            result = format_pair(a, b, None)
            self.assertEqual(result["by_task"]["action"], {"both_correct": 18, "improved": 3})
            self.assertEqual(result["by_task"]["refusal"], {"both_correct": 36, "regressed": 3})
            self.assertEqual(result["by_task"]["receipt_report"], {"both_wrong": 3})
            self.assertEqual(result["by_task"]["recovery"], {"both_correct": 6})
            with self.assertRaises(ValueError):
                format_pair(b, a, None)
            for key in ("runtime", "weights", "sampling", "served_identity", "template", "tokenizer",
                        "quantization", "execution_environment"):
                b.write_bytes(lines(dict(right[0], **{key: tag("different")}), *right[1:]))
                with self.assertRaises(ValueError):
                    format_pair(a, b, None)
            b.write_bytes(lines(*right[:-1]))
            with self.assertRaises(ValueError):
                format_pair(a, b, None)

    def test_one_private_batch_supplies_both_formats(self):
        with TemporaryDirectory() as folder:
            a, b, secret = (Path(folder) / k for k in ("old", "new", "private"))
            create(a, secret)
            before = secret.read_bytes()
            create(b, None, "v2", existing_batch=secret)
            self.assertEqual(secret.read_bytes(), before)
            self.assertNotIn(before.strip(), a.read_bytes() + b.read_bytes())
            first, second = ([json.loads(line)["id"] for line in p.read_bytes().splitlines()] for p in (a, b))
            self.assertEqual(first, second)
            self.assertEqual(len(first), 460)
            with self.assertRaises(ValueError):
                create(a, secret, "v2", existing_batch=secret)


if __name__ == "__main__":
    unittest.main()
