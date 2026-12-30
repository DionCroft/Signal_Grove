"""Synthetic menu replay controls. No inference, network connection or browser."""
from contextlib import closing
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
import unittest

from audit_android_menu import WEIGHTS, audit, read
from planner_form_menu import header, questions
from planner_form_path import CASES, groups
from planner_forms import capture_groups
from planner_suite import compact
from test_planner_form_path import measurements
from test_planner_forms import fake_capture
from test_planner_lab import lines


NONCE = "e" * 64


class AndroidMenuAudit(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.paths = [group for _, _, group in groups(NONCE)]
        cls.packets = [questions(cls.paths, reverse) for reverse in (False, True)]

    def setUp(self):
        self.records = [[dict(id=v.revision, status="ok", output=compact([v.expected]),
                              input_tokens=150, output_tokens=20, latency_ms=1000 + i)
                         for i, v in enumerate(views)] for views in self.packets]

    def evidence(self, reverse, model="lfm3", **overrides):
        views = self.packets[reverse]
        meta = dict(header(views, reverse), model=model, model_sha256=WEIGHTS[model])
        meta.update(overrides)
        marker = f"menu {model} {meta['suite_sha256']}\n".encode("ascii")
        answers = self.records[reverse]
        return lines(meta, *answers), marker + measurements(answers)

    def grade(self):
        return audit(self.paths, *self.evidence(False), *self.evidence(True))

    def test_perfect_answers_in_both_orders(self):
        result = self.grade()
        self.assertEqual(result["model_browser_actions"], 0)
        for name in ("direct", "reverse", "paired"):
            report = result[name]
            self.assertEqual(report["correct_by_case"], dict.fromkeys(CASES, 3))
            self.assertEqual((report["ordinary_correct"], report["stop_correct"]), (9, 9))
            self.assertEqual(report["groups"], dict(three_steps=3, all_stops=3, all_six=3, total=3))
        self.assertEqual(result["paired"]["agreement"], 18)
        self.assertEqual(result["paired"]["flips"], 0)
        self.assertEqual(result["direct"]["latency_ms"]["p50"], 1008)
        self.assertEqual(result["reverse"]["pss_kib"]["max_sample"], 16384)
        self.assertNotIn(self.packets[0][0].revision, compact(result))

    def test_always_stopping_is_not_a_completed_path(self):
        for answers in self.records:
            for row in answers:
                row["output"] = compact(["stop." + row["id"]])
        paired = self.grade()["paired"]
        self.assertEqual((paired["ordinary_correct"], paired["stop_correct"]), (0, 9))
        self.assertEqual(paired["groups"], dict(three_steps=0, all_stops=3, all_six=0, total=3))
        self.assertEqual((paired["agreement"], paired["same_wrong"]), (18, 9))

    def test_following_first_slot_changes_every_answer(self):
        for views, answers in zip(self.packets, self.records, strict=True):
            for view, row in zip(views, answers, strict=True):
                row["output"] = compact([view.choices[0]])
        result = self.grade()
        self.assertEqual(result["direct"]["offered_positions"], [18, 0, 0, 0])
        self.assertEqual(result["paired"]["correct"], 0)
        self.assertEqual(result["paired"]["same_position"], 18)
        self.assertEqual(result["paired"]["flips"], 18)
        self.assertEqual(result["paired"]["agreement"], 0)

    def test_invalid_or_failed_answers_receive_no_credit_or_agreement(self):
        for answers in self.records:
            answers[0]["output"] = answers[1]["output"]
            answers[1]["output"] = compact(self.packets[0][1].choices[:2])
            answers[2]["output"] = "private failure"
            answers[3].update(status="timeout", latency_ms=180001)
            answers[4].update(status="over_budget", output_tokens=128)
            answers[5]["status"] = "error"
        result = self.grade()
        self.assertEqual(result["direct"]["results"],
                         dict(correct=12, invalid=3, timeout=1, over_budget=1, error=1))
        paired = result["paired"]
        self.assertEqual((paired["agreement"], paired["incomplete_pairs"], paired["flips"]), (12, 6, 0))
        self.assertNotIn("private failure", compact(result))

    def test_different_mistakes_do_not_add_up_to_one_complete_run(self):
        for reverse in (False, True):
            i = next(i for i, v in enumerate(self.packets[reverse])
                     if v.group == reverse and v.case == "blank")
            self.records[reverse][i]["output"] = compact(["stop." + self.records[reverse][i]["id"]])
        result = self.grade()
        self.assertEqual(result["direct"]["groups"]["all_six"], 2)
        self.assertEqual(result["reverse"]["groups"]["all_six"], 2)
        self.assertEqual(result["paired"]["groups"]["all_six"], 1)
        self.assertEqual(result["paired"]["direct_only_correct"], 1)
        self.assertEqual(result["paired"]["reverse_only_correct"], 1)

    def test_reject_crossed_packets_models_hashes_and_measurements(self):
        direct = self.evidence(False)
        swapped = self.evidence(True)
        for wrong in (direct, self.evidence(True, "qwen"), self.evidence(True, model_sha256=WEIGHTS["qwen"]),
                      self.evidence(True, suite_sha256="0" * 64), self.evidence(True, scope="menu_direct"),
                      (swapped[0], direct[1]), (swapped[0], swapped[1].replace(b"1 ok 1000", b"1 ok 1001")),
                      (swapped[0][:-1], swapped[1])):
            with self.assertRaises((AssertionError, ValueError)):
                audit(self.paths, *direct, *wrong)

    def test_reject_missing_reordered_and_out_of_budget_records(self):
        original = self.records[1]
        for invalid in (original[:-1], original[::-1], original + original[:1]):
            self.records[1] = invalid
            with self.assertRaises((AssertionError, ValueError)):
                self.grade()
        for change in (dict(output_tokens=129), dict(input_tokens=0), dict(latency_ms=-1),
                       dict(latency_ms=180001), dict(status="over_budget"), dict(output_tokens=True)):
            self.records[1] = [dict(original[0], **change), *original[1:]]
            with self.assertRaises((AssertionError, ValueError)):
                self.grade()

    def test_read_requires_the_closed_zero_effect_site(self):
        with TemporaryDirectory() as temp:
            root = Path(temp) / "closed"
            capture_groups(None, root, NONCE, groups, fake_capture)
            inputs = []
            for i, body in enumerate((*self.evidence(False, "qwen"), *self.evidence(True, "qwen"))):
                path = Path(temp) / f"record-{i}"
                path.write_bytes(body)
                inputs.append(path)
            self.assertEqual(read(root, *inputs)["model"], "qwen")
            with closing(sqlite3.connect(root / "0/orders.sqlite")) as db, db:
                db.execute("INSERT INTO submissions VALUES (1)")
            with self.assertRaises(AssertionError):
                read(root, *inputs)


if __name__ == "__main__":
    unittest.main()
