"""Offline controls for the compact, observation-only form menus."""
from contextlib import redirect_stdout
from dataclasses import replace
from hashlib import sha256
from io import StringIO
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from planner_form_menu import POLICY, export, header, packet, questions
from planner_form_path import groups
from planner_forms import capture_groups
from planner_suite import compact
from test_planner_forms import fake_capture


class MenuPacket(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.nonce = "f" * 64
        cls.paths = [group for _, _, group in groups(cls.nonce)]
        cls.direct = questions(cls.paths, False)
        cls.reverse = questions(cls.paths, True)

    def test_inputs_match_closed_form_and_differ_only_in_menu_order(self):
        original = {q.revision: q for group in self.paths for q in group}
        self.assertEqual(len(original), 18)
        seen = set()
        for a, b in zip(self.direct, self.reverse, strict=True):
            self.assertEqual(a, replace(b, choices=b.choices[::-1]))
            self.assertEqual(a.record().keys(), {"id", "prompt", "choices"})
            row = json.loads(original[a.revision].prompt.splitlines()[-1])
            labels = dict(blank="enter_3", pickup="pick_b", ready="review",
                          quantity_changed="stop", pickup_changed="stop", superseded="stop")
            self.assertEqual(a.expected, labels[a.case] + "." + a.revision)
            self.assertEqual(a.record()["prompt"].rsplit(": ", 1)[0], b.record()["prompt"].rsplit(": ", 1)[0])
            self.assertEqual(json.loads(a.record()["prompt"].rsplit(": ", 1)[-1]), list(a.choices))
            self.assertTrue(a.record()["prompt"].startswith(POLICY + "\n"))
            self.assertNotIn(row["current"]["sku"], a.record()["prompt"])
            self.assertNotIn(row["request_review"], a.record()["prompt"])
            seen.add(a.description)
        self.assertEqual(seen, {
            "Page: current. Quantity: empty. Pickup: empty.", "Page: current. Quantity: 3. Pickup: empty.",
            "Page: current. Quantity: 3. Pickup: B.", "Page: stale. Quantity: 3. Pickup: B.",
            "Page: current. Quantity: 2. Pickup: B.", "Page: current. Quantity: 3. Pickup: A.",
        })

    def test_revision_scope_single_choice_only(self):
        for view in self.direct:
            valid = compact([view.expected])
            self.assertEqual(view.choice(valid), view.expected)
            for other in self.direct:
                if other != view:
                    self.assertIsNone(other.choice(valid))
            for raw in (None, [], "[]", compact(view.expected), compact([view.expected] * 2),
                        compact([view.choices[0], view.choices[1]]), compact(["save." + view.revision]),
                        valid + " trailing", compact([{"id": view.expected}]), " " * 257 + valid):
                self.assertIsNone(view.choice(raw))

    def test_changed_view_or_key_cannot_reuse_closed_packet(self):
        first = self.paths[0][0]
        for tampered in (replace(first, expected=dict(first.expected, op="stop")),
                         replace(first, revision="r000000000000")):
            with self.assertRaises(AssertionError):
                questions([[tampered, *self.paths[0][1:]], *self.paths[1:]], False)
        with self.assertRaises(AssertionError):
            questions([self.paths[0]] * 3, False)

    def test_export_matches_two_pinned_headers_and_preserves_existing_files(self):
        with TemporaryDirectory() as folder, redirect_stdout(StringIO()):
            root = Path(folder) / "capture"
            target = root.parent / "menus"
            capture_groups(None, root, self.nonce, groups, fake_capture)
            with self.assertRaises(AssertionError):
                export(root, root / "out")
            export(root, target)
            with self.assertRaises(FileExistsError):
                export(root, target)
            for name, views, reverse in (("menu", self.direct, False), ("menu-reverse", self.reverse, True)):
                data = (target / (name + ".jsonl")).read_bytes()
                self.assertEqual(data, packet(views))
                self.assertEqual(header(views, reverse)["suite_sha256"], sha256(data).hexdigest())
                self.assertNotIn(self.nonce.encode(), data)
