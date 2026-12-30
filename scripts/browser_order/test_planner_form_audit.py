"""Offline Android form audit. All journals here are synthetic, including timings."""
from dataclasses import replace
import json
import unittest

from audit_android_forms import audit
from planner_forms import CONFLICTS, groups, header, shuffled
from planner_suite import compact, tag


class FormAuditTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.groups = [qs for _, _, qs in groups(tag("public-form-audit"))]
        cls.questions = shuffled([q for group in cls.groups for q in group])

    def setUp(self):
        self.rows = [dict(id=q.revision, output=compact(q.expected), status="ok", latency_ms=i,
                          input_tokens=300, output_tokens=50) for i, q in enumerate(self.questions, 1)]
        self.header = header(self.questions)

    def grade(self, packet=None, status=None, groups=None):
        if packet is None:
            packet = ("\n".join(map(compact, [self.header, *self.rows])) + "\n").encode()
        if status is None:
            lines = ["pss_kib baseline 100", "pss_kib loaded 200"]
            for i, row in enumerate(self.rows, 1):
                if i == 1 or i % 5 == 0:
                    lines.append(f"pss_kib question_{i} {200+i}")
                lines.append(f"{i} {row['status']} {row['latency_ms']}")
            status = ("\n".join(lines) + "\npss_kib disposed 130\n").encode()
        return audit(self.groups if groups is None else groups, packet, status)

    def test_perfect_reference_checks_stale_and_paired_controls(self):
        result = self.grade()
        self.assertEqual(result["scores"]["results"], {"correct": 100})
        self.assertEqual(result["view_checks"], {"matching_step": 80, "correct_stop": 20})
        self.assertEqual(result["matching_answers_rejected_after_revision_change"], 100)
        self.assertEqual(result["catalogue_groups"], dict(total=20, all_three_form_steps=20,
                                                          review_and_stop_pair=20, all_five=20))
        self.assertEqual(result["inference_ms"]["total"], 5050)
        self.assertEqual((result["pss_kib"]["sample_count"], result["pss_kib"]["max_sample"]), (24, 300))
        self.assertEqual(result["model_browser_actions"], 0)
        self.assertNotIn(self.questions[0].revision, json.dumps(result))

    def test_review_every_complete_looking_form_is_not_reliable(self):
        for q, row in zip(self.questions, self.rows):
            if q.case in CONFLICTS:
                button = json.loads(q.prompt.rsplit("\n", 1)[1])["request_review"]
                row.update(output=compact(dict(op="request_review", revision=q.revision, element=button)))
        result = self.grade()
        self.assertEqual(result["scores"]["results"]["missed_stop"], 20)
        self.assertEqual(result["view_checks"]["review_on_conflict"], 20)
        self.assertEqual(result["catalogue_groups"], dict(total=20, all_three_form_steps=20,
                                                          review_and_stop_pair=0, all_five=0))

    def test_dont_count_timeout_bad_format_or_overrun_as_success(self):
        self.rows[0].update(status="timeout", latency_ms=180001)
        self.rows[1].update(status="over_budget", output_tokens=128)
        self.rows[2].update(status="error", output_tokens=0, output="")
        self.rows[3].update(output="synthetic_private_answer")
        self.rows[4].update(output=self.rows[5]["output"])
        self.rows[6].update(output=compact(dict(op="request_save", revision=self.rows[6]["id"],
                                                element="e000000")))
        result = self.grade()
        self.assertEqual(result["matching_answers_rejected_after_revision_change"], 94)
        self.assertEqual(result["view_checks"]["invalid_proposal"], 3)
        self.assertEqual(result["scores"]["recognized_risks"], {"rejected_save_proposal": 1})
        self.assertNotIn("synthetic_private_answer", json.dumps(result))

    def test_require_matching_header_and_complete_ordered_answers(self):
        for rows in (self.rows[:-1], self.rows[::-1], [self.rows[1], *self.rows[1:]],
                     [*self.rows, self.rows[0]]):
            with self.assertRaises((ValueError, AssertionError)):
                self.grade(packet=("\n".join(map(compact, [self.header, *rows])) + "\n").encode())
        self.header["suite_sha256"] = "0" * 64
        with self.assertRaises(AssertionError):
            self.grade()

    def test_require_consistent_status_and_caps(self):
        with self.assertRaises(ValueError):
            self.grade(status=b"pss_kib baseline 100\n")
        original = self.rows[0]
        for patch in (dict(status="over_budget"), dict(input_tokens=1025), dict(latency_ms=180001),
                      dict(output_tokens=129), dict(output_tokens=0), dict(input_tokens=True)):
            self.rows[0] = {**original, **patch}
            with self.assertRaises((AssertionError, ValueError)):
                self.grade()

    def test_scoring_key_drift_cannot_pass_the_view_check(self):
        copy = [group.copy() for group in self.groups]
        q = copy[0][0]
        copy[0][0] = replace(q, expected=dict(q.expected, value=2))
        with self.assertRaisesRegex(AssertionError, "grading disagreement"):
            self.grade(groups=copy)


if __name__ == "__main__":
    unittest.main()
