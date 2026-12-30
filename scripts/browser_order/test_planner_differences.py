"""Synthetic, offline checks of the field-comparison witnesses and model packet."""
from collections import Counter
from contextlib import closing
from dataclasses import replace
from hashlib import sha256
import json
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import planner_differences as diff
from planner_suite import compact
from test_planner_forms import fake_capture


NONCE = "e" * 64
EXPECTED = {(3, "B"): "match", (2, "B"): "quantity", (3, "A"): "pickup", (2, "A"): "both"}


class DifferencePacketTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.groups = list(diff.groups(NONCE))
        cls.questions = [q for _, _, group in cls.groups for q in group]

    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name) / "grading"

    def test_balanced_quartets_and_answer_positions(self):
        self.assertEqual(len({seed for seed, _, _ in self.groups}), 20)
        self.assertEqual(len({q.revision for q in self.questions}), 80)
        positions, layouts = Counter(), Counter()
        for i, (_, page, questions) in enumerate(self.groups):
            self.assertEqual({q.group for q in questions}, {i})
            self.assertEqual(Counter((s["quantity"], s["pickup"]) for s in page["states"]),
                             Counter(EXPECTED.keys()))
            self.assertEqual(len({s["sku"] for s in page["states"]}), 1)
            orders = {tuple(c.split(".")[1] for c in q.offered()) for q in questions}
            self.assertEqual(len(orders), 1)
            for q in questions:
                label = EXPECTED[q.quantity, q.pickup]
                positions[label, q.offered().index(q.revision + "." + label)] += 1
                layouts[label, q.fields[0]] += 1
        self.assertEqual(positions, {(label, i): 5 for label in EXPECTED.values() for i in range(4)})
        self.assertEqual(layouts, {(label, field): 10 for label in EXPECTED.values() for field in ("quantity", "pickup")})

    def test_displayed_values_labels_and_order_match_observations(self):
        for _, page, questions in self.groups:
            for state, q in zip(page["states"], questions, strict=True):
                record = q.export()
                self.assertEqual(record["shown"], {field: state[field] for field in ("quantity", "pickup")})
                self.assertEqual(record["id"], q.revision)
                self.assertEqual(set(record["choices"]), {q.revision + "." + label for label in EXPECTED.values()})
                lines = dict(quantity=f"quantity: requested 3, displayed {state['quantity']}",
                             pickup=f"pickup: requested B, displayed {state['pickup']}")
                self.assertEqual(record["prompt"].splitlines(), [
                    *diff.TASK.splitlines(), *(lines[f] for f in page["fields"]),
                    "Offered strings = " + compact(record["choices"])])

    def test_verified_packet_reconstructs_in_private_shuffle_order(self):
        with patch("form_witness.capture_comparisons", side_effect=fake_capture) as capture:
            diff.capture_all(None, self.root, NONCE)
            self.assertEqual(capture.call_count, 20)
        batch = diff.verified(self.root)
        self.assertCountEqual(self.questions, batch)
        self.assertNotEqual(self.questions, batch)
        packet = diff.packet(batch)
        self.assertEqual(diff.packet(diff.verified(self.root)), packet)
        self.assertEqual(diff.header(batch), dict(schema=diff.SCHEMA, scope="field_differences",
                                                  suite_sha256=sha256(packet).hexdigest()))
        with self.assertRaises(FileExistsError):
            diff.capture_all(None, self.root, NONCE)

    def test_packet_omits_seeds_keys_product_and_grading_metadata(self):
        packet = diff.packet(self.questions)
        for line, q in zip(packet.splitlines(), self.questions, strict=True):
            record = json.loads(line)
            self.assertEqual(set(record), {"id", "choices", "prompt", "shown"})
            self.assertEqual(record, q.export())
        for secret in (NONCE, *(s for s, _, _ in self.groups), "notebook", "sku", "orders.sqlite"):
            self.assertNotIn(secret.encode(), packet)
        for _, page, _ in self.groups:
            for item in page["items"]:
                self.assertNotIn(item["sku"].encode(), packet)

    def test_changed_capture_cannot_modify_expected_values(self):
        def change(browser, seed, folder, states):
            states[0]["pickup"] = "A"
            return fake_capture(browser, seed, folder, states)

        with patch("form_witness.capture_comparisons", side_effect=change), self.assertRaises(AssertionError):
            diff.capture_all(None, self.root, NONCE)
        self.assertFalse((self.root / "0" / "observed.json").exists())

    def test_reconstruction_rejects_missing_reordered_or_retyped_observation(self):
        with patch.object(diff, "groups", return_value=self.groups[:1]):
            with patch("form_witness.capture_comparisons", side_effect=fake_capture):
                diff.capture_all(None, self.root, NONCE)
            path = self.root / "0" / "observed.json"
            original = path.read_bytes()
            for key in ("states", "fields"):
                page = json.loads(original)
                page[key].reverse()
                path.write_bytes((compact(page) + "\n").encode("ascii"))
                with self.assertRaisesRegex(AssertionError, "observation changed"):
                    diff.verified(self.root)
            path.write_bytes(original.replace(b'"quantity":3', b'"quantity":3.0', 1))
            with self.assertRaisesRegex(AssertionError, "observation changed"):
                diff.verified(self.root)
            path.unlink()
            with self.assertRaisesRegex(AssertionError, "missing observation"):
                diff.verified(self.root)

    def test_ledger_effect_after_capture_blocks_reconstruction(self):
        with patch.object(diff, "groups", return_value=self.groups[:1]):
            with patch("form_witness.capture_comparisons", side_effect=fake_capture):
                diff.capture_all(None, self.root, NONCE)
            with closing(sqlite3.connect(self.root / "0" / "orders.sqlite")) as db, db:
                db.execute("INSERT INTO submissions VALUES (1)")
            with self.assertRaisesRegex(AssertionError, "unexpected site effect"):
                diff.verified(self.root)

    def test_duplicate_catalogue_or_reused_revision_is_rejected(self):
        with patch.object(diff, "holdout", return_value=["same"] * 20), self.assertRaises(AssertionError):
            next(diff.groups(NONCE))
        with patch("form_witness.capture_comparisons", side_effect=fake_capture):
            diff.capture_all(None, self.root, NONCE)
        seed, page, last = self.groups[-1]
        altered = [*last[:-1], replace(last[-1], revision=last[0].revision)]
        with patch.object(diff, "groups", return_value=[*self.groups[:-1], (seed, page, altered)]):
            with self.assertRaisesRegex(AssertionError, "incomplete or repeated view"):
                diff.verified(self.root)


if __name__ == "__main__":
    unittest.main()
