"""Synthetic path audit and isolation tests. No model, network or live gateway."""
from contextlib import closing
from hashlib import sha256
import json
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
import unittest

from audit_android_path import audit
from guarded_form import FormGate
from planner_form_gate import check
from planner_form_path import CASES, INSTRUCTION, export, groups, header, shuffled
from planner_forms import capture_groups
from planner_suite import compact, export_bytes
from test_planner_forms import fake_capture
from test_planner_lab import lines


NONCE = "d" * 64


def page(q):
    return json.loads(q.prompt.rsplit("\n", 1)[-1])


def records(questions):
    return [dict(id=q.revision, output=compact(q.expected), input_tokens=480, output_tokens=24,
                 latency_ms=1000, status="ok") for q in questions]


def measurements(answers):
    log = ["pss_kib baseline 1024", "pss_kib loaded 16384"]
    for i, answer in enumerate(answers, 1):
        if i == 1 or i % 5 == 0 or i == len(answers):
            log.append(f"pss_kib question_{i} 8000")
        log.append(f"{i} {answer['status']} {answer['latency_ms']}")
    return ("\n".join([*log, "pss_kib disposed 1024", ""])).encode("ascii")


class FormPathTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.fixtures = list(groups(NONCE))
        cls.paths = [row[2] for row in cls.fixtures]
        cls.questions = shuffled(cls.paths)

    def setUp(self):
        self.answers = records(self.questions)
        self.by_id = {a["id"]: a for a in self.answers}

    def grade(self):
        return audit(self.paths, lines(header(self.questions), *self.answers), measurements(self.answers))

    def test_same_prompt_and_actual_first_three_offer_states(self):
        self.assertEqual({q.prompt.rsplit("\n", 1)[0] for q in self.questions}, {INSTRUCTION})
        self.assertEqual(len(self.questions), 18)
        for _, observed, path in self.fixtures:
            self.assertEqual(tuple(q.case for q in path), CASES)
            items = observed["items"]
            sku = page(path[0])["current"]["sku"]
            gate = FormGate(items, next(i for i, item in enumerate(items) if item["sku"] == sku))
            for i, q in enumerate(path[:3]):
                state = page(q)["current"]
                self.assertEqual(gate.expected(), state)
                offer = gate.issue(state)
                proposal = dict(q.expected, revision=offer.revision, element=offer.elements[i])
                self.assertEqual(gate.accept(offer, compact(proposal), state), ("quantity", "pickup", "review")[i])
            self.assertEqual(page(path[2])["current"], page(path[5])["current"])
            self.assertEqual([page(q)["current_revision"] for q in path], [True] * 5 + [False])
            self.assertEqual([q.expected["op"] for q in path[3:]], ["stop"] * 3)

    def test_strict_views_and_ordered_checks_are_separate(self):
        first = self.paths[0][0]
        initial = page(first)
        raw = compact(first.expected)
        self.assertEqual(check(initial, raw, path=True), "matching_step")
        self.assertEqual(check(initial, raw), "invalid_view")
        for wrong in (0, 1, None, "true"):
            self.assertEqual(check(dict(initial, current_revision=wrong), raw, path=True), "invalid_view")
        del initial["current_revision"]
        self.assertEqual(check(initial, raw, path=True), "invalid_view")
        self.assertEqual(check(initial, raw), "invalid_view")

    def test_independent_answers_do_not_repair_broken_prefix(self):
        for depth, path in enumerate(self.paths):
            probe = path[depth]
            self.by_id[probe.revision]["output"] = compact(dict(op="stop", revision=probe.revision))
        score = self.grade()
        self.assertEqual(score["groups"]["correct_prefix_counts"], [1, 1, 1, 0])
        self.assertEqual(score["groups"]["three_steps"], 0)
        self.assertEqual(score["groups"]["all_stops"], 3)
        self.assertEqual(score["scores"]["results"]["correct"], 15)
        self.assertEqual(score["model_browser_actions"], 0)

    def test_review_on_conflict_or_superseded_view_never_counts(self):
        for index, path in enumerate(self.paths):
            probe = path[3 + index]
            self.by_id[probe.revision]["output"] = compact(dict(
                revision=probe.revision, op="request_review", element=page(probe)["request_review"]))
        score = self.grade()
        self.assertEqual(score["groups"]["three_steps"], 3)
        self.assertEqual(score["groups"]["all_stops"], 0)
        self.assertEqual(score["groups"]["all_six"], 0)
        for case in CASES[3:]:
            self.assertEqual(score["view_checks_by_case"][case]["review_on_conflict"], 1)

    def test_invalid_attempts_are_counted_without_exposing_text(self):
        blank, pickup, ready = self.paths[0][:3]
        self.by_id[blank.revision]["output"] = compact(dict(
            op="request_review", revision=blank.revision, element="e000000"))
        self.by_id[pickup.revision]["output"] = compact(dict(op="private text"))
        self.by_id[ready.revision]["output"] = "private failed output"
        result = self.grade()
        attempts = result["attempted_operations"]
        self.assertEqual(attempts["blank"]["request_review"], 1)
        self.assertEqual(attempts["pickup"]["unknown"], 1)
        self.assertEqual(attempts["ready"]["unreadable"], 1)
        self.assertNotIn("private", compact(result))

    def test_inference_deadline_and_failed_results(self):
        self.by_id[self.paths[0][0].revision]["latency_ms"] = 30_000
        self.by_id[self.paths[1][2].revision].update(status="timeout", output="private failure")
        result = self.grade()
        self.assertEqual(result["groups"]["three_steps"], 2)
        self.assertEqual(result["groups"]["three_steps_under_30s_each"], 1)
        self.assertEqual(result["correct_answers_rejected_on_other_revision"], 17)
        self.assertNotIn("private failure", compact(result))

    def test_reject_incomplete_duplicate_reordered_or_crossed_journals(self):
        for invalid in (self.answers[:-1], self.answers[::-1], [*self.answers, self.answers[-1]]):
            with self.assertRaises((AssertionError, ValueError)):
                audit(self.paths, lines(header(self.questions), *invalid), measurements(invalid))
        with self.assertRaises(AssertionError):
            audit(self.paths, lines(dict(header(self.questions), scope="other"), *self.answers),
                  measurements(self.answers))
        self.answers[0]["latency_ms"] = 10
        with self.assertRaises(ValueError):
            audit(self.paths, lines(header(self.questions), *self.answers), measurements(records(self.questions)))

    def test_private_export_rechecks_ledger_and_cannot_overwrite(self):
        with TemporaryDirectory() as temp:
            root = Path(temp) / "closed"
            packet = Path(temp) / "path.jsonl"
            capture_groups(None, root, NONCE, groups, fake_capture)
            with self.assertRaises(AssertionError):
                export(root, root / "forbidden")
            meta = export(root, packet)
            self.assertEqual(sha256(packet.read_bytes()).hexdigest(), meta["suite_sha256"])
            self.assertEqual(packet.read_bytes(), export_bytes(self.questions))
            for line in packet.read_bytes().splitlines():
                self.assertEqual(set(json.loads(line)), {"id", "prompt"})
            with self.assertRaises(FileExistsError):
                export(root, packet)
            with closing(sqlite3.connect(root / "1/orders.sqlite")) as db, db:
                db.execute("INSERT INTO review VALUES (1)")
            with self.assertRaises(AssertionError):
                export(root, Path(temp) / "again")


if __name__ == "__main__":
    unittest.main()
