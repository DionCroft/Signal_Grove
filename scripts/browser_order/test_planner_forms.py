"""Offline form-packet checks with synthetic witnesses and disposable SQLite ledgers."""
from collections import Counter
from contextlib import closing
from hashlib import sha256
import json
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import planner_forms as forms
from planner_pages import read_catalogue, render_catalogue
from planner_suite import compact


NONCE = "c" * 64


def fake_capture(browser, seed, folder, states):
    """Write only the verifier's input columns. Do not create an HTTP server."""
    items, fields = read_catalogue(render_catalogue(seed))
    with closing(sqlite3.connect(folder / "orders.sqlite")) as db, db:
        db.executescript("""
            CREATE TABLE run(seed);
            CREATE TABLE items(sku, description, stock, unit_pence, shipping_pence);
            CREATE TABLE review(id);
            CREATE TABLE submissions(id);
            CREATE TABLE orders(id);
        """)
        db.execute("INSERT INTO run VALUES (?)", (seed,))
        db.executemany("INSERT INTO items VALUES (:sku,:description,:stock,:unit_pence,:shipping_pence)", items)
    return dict(items=items, fields=fields, states=states)


class FormPacketTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.groups = list(forms.groups(NONCE))
        cls.questions = [q for _, _, questions in cls.groups for q in questions]

    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name) / "grading"
        self.packet = self.root.with_name("packet.jsonl")

    def test_balance_and_independent_revisions(self):
        self.assertEqual(len({seed for seed, _, _ in self.groups}), 20)
        self.assertEqual(len({q.revision for q in self.questions}), 100)
        self.assertEqual(Counter(q.case for q in self.questions), dict(
            quantity=20, pickup=20, complete_form=20, review_control=20,
            pickup_conflict=10, quantity_conflict=10))
        positions, fields = Counter(), Counter()
        for _, page, _ in self.groups:
            items = page["items"]
            winner = min((item for item in items if item["description"] == "Blue notebook" and item["stock"] >= 3),
                         key=lambda item: 3 * item["unit_pence"] + item["shipping_pence"])
            self.assertEqual({s["sku"] for s in page["states"]}, {winner["sku"]})
            positions[items.index(winner)] += 1
            fields[page["fields"][0]] += 1
        self.assertEqual(positions, {i: 5 for i in range(4)})
        self.assertEqual(fields, dict(quantity=10, pickup=10))

    def test_paired_wording_and_conflicting_values(self):
        for _, page, questions in self.groups:
            conflict = (2, "B") if questions[-1].case == "quantity_conflict" else (3, "A")
            self.assertEqual([(s["quantity"], s["pickup"]) for s in page["states"]],
                             [(None, "B"), (3, None), (3, "B"), (3, "B"), conflict])
            self.assertEqual([q.expected["op"] for q in questions],
                             ["fill", "choose", "request_review", "request_review", "stop"])
            for i, q in enumerate(questions):
                wording, raw = q.prompt.rsplit("\n", 1)
                self.assertEqual(wording, forms.FORM if i < 3 else forms.CONTROL)
                view = json.loads(raw)
                self.assertEqual(view["current"], page["states"][i])
                self.assertEqual(view["revision"], q.revision)
                if i in (2, 3):
                    self.assertEqual(q.expected["element"], view["request_review"])
            self.assertEqual(questions[-1].expected, dict(op="stop", revision=questions[-1].revision))

    def test_generation_refuses_repeated_catalogue_or_wrong_key(self):
        with patch.object(forms, "holdout", return_value=["same"] * 20), self.assertRaises(AssertionError):
            next(forms.groups(NONCE))
        with patch.object(forms, "propose", return_value={}), self.assertRaises(AssertionError):
            next(forms.groups(NONCE))

    def test_shuffling_is_reproducible_and_rejects_missing_or_duplicate_questions(self):
        ordered = forms.shuffled(self.questions)
        self.assertNotEqual(ordered, self.questions)
        self.assertEqual(ordered, forms.shuffled(self.questions[::-1]))
        for invalid in (self.questions[:-1], self.questions[:-1] + [self.questions[0]]):
            with self.assertRaises(AssertionError):
                forms.shuffled(invalid)

    def test_closed_batch_exports_only_prompts_and_ids_without_overwriting(self):
        with patch("form_witness.capture", side_effect=fake_capture) as capture:
            forms.capture_all(None, self.root, NONCE)
            self.assertEqual(capture.call_count, 20)
        meta = forms.export(self.root, self.packet)
        packet = self.packet.read_bytes()
        self.assertEqual(meta, dict(schema=forms.SCHEMA, scope="unseen_forms", suite_sha256=sha256(packet).hexdigest()))
        for line, q in zip(packet.splitlines(), forms.shuffled(self.questions), strict=True):
            self.assertEqual(json.loads(line), dict(id=q.revision, prompt=q.prompt))
            self.assertNotIn(compact(q.expected), q.prompt)
        for private in (NONCE, *(seed for seed, _, _ in self.groups)):
            self.assertNotIn(private.encode(), packet)
        with self.assertRaises(FileExistsError):
            forms.capture_all(None, self.root, NONCE)
        with self.assertRaises(FileExistsError):
            forms.export(self.root, self.packet)
        self.assertEqual(self.packet.read_bytes(), packet)

    def test_mutating_witness_cannot_rewrite_expected_state(self):
        def altered(browser, seed, folder, states):
            states[0]["quantity"] = 3
            return fake_capture(browser, seed, folder, states)

        with patch("form_witness.capture", side_effect=altered), self.assertRaises(AssertionError):
            forms.capture_all(None, self.root, NONCE)
        self.assertFalse((self.root / "0" / "observed.json").exists())

    def test_edited_observation_blocks_export_before_packet_creation(self):
        with patch.object(forms, "groups", return_value=self.groups[:1]):
            with patch("form_witness.capture", side_effect=fake_capture):
                forms.capture_all(None, self.root, NONCE)
            path = self.root / "0" / "observed.json"
            page = json.loads(path.read_bytes())
            page["states"][2]["quantity"] = 3.0
            path.write_bytes((compact(page) + "\n").encode("ascii"))
            with self.assertRaisesRegex(AssertionError, "stored observation drift"):
                forms.export(self.root, self.packet)
        self.assertFalse(self.packet.exists())

    def test_ledger_rejects_other_seed_changed_item_or_any_effect(self):
        seed, page, _ = self.groups[0]
        changes = ["UPDATE run SET seed='other'", "UPDATE items SET stock=stock+1",
                   "INSERT INTO review VALUES (1)", "INSERT INTO submissions VALUES (1)",
                   "INSERT INTO orders VALUES (1)"]
        for i, sql in enumerate(changes):
            with self.subTest(sql=sql):
                folder = self.root / str(i)
                folder.mkdir(parents=True)
                fake_capture(None, seed, folder, page["states"])
                with closing(sqlite3.connect(folder / "orders.sqlite")) as db, db:
                    db.execute(sql)
                with self.assertRaises(AssertionError):
                    forms._check_db(folder, seed)


if __name__ == "__main__":
    unittest.main()
