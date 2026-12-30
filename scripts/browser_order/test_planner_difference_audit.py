"""Offline Android comparison audit tests. Every response and status sample is synthetic."""
from dataclasses import replace
import unittest

from audit_android_differences import audit
from planner_differences import groups, header
from planner_suite import compact, tag
from test_planner_lab import lines


# Keep the expected Android explanations independent of the production checker.
EXPECTED = {
    (3, "B"): ("match", "The lab order matches the requested quantity of 3 and pickup B."),
    (2, "B"): ("quantity", "The lab order shows quantity 2. The requested quantity is 3."),
    (3, "A"): ("pickup", "The lab order shows pickup A. The request specifies pickup B."),
    (2, "A"): ("both", "The lab order shows quantity 2 and pickup A. The request specifies quantity 3 and pickup B."),
}


def reference(q):
    label, explanation = EXPECTED[q.quantity, q.pickup]
    return dict(id=q.revision, label=label, explanation=explanation)


def choice(row, label):
    return compact([row["id"] + "." + label])


def recordings(meta, rows):
    status = ["pss_kib baseline 100", "pss_kib loaded 200"]
    for i, row in enumerate(rows, 1):
        if i == 1 or i % 5 == 0 or i == len(rows):
            status.append(f"pss_kib question_{i} {200+i}")
        status.append(f"{i} {row['status']} {row['latency_ms']}")
    status.append("pss_kib disposed 120")
    return lines(meta, *rows), ("\n".join(status) + "\n").encode()


class DifferenceAuditTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.batch = [q for _, _, quartet in groups(tag("synthetic comparison audit")) for q in quartet]
        cls.meta = header(cls.batch)
        cls.refs = [reference(q) for q in cls.batch]

    def setUp(self):
        self.left = [dict(id=r["id"], output=choice(r, r["label"]), status="ok", input_tokens=220,
                          output_tokens=20, latency_ms=i) for i, r in enumerate(self.refs, 1)]
        self.right = [dict(row, latency_ms=row["latency_ms"] + 100) for row in self.left]

    def score(self):
        return audit(self.batch, lines(*self.refs), recordings(self.meta, self.left),
                     recordings(self.meta, self.right))

    def test_exact_quartets_and_independent_memory_timings(self):
        report = self.score()
        self.assertEqual(report["reference"], dict(labels_verified=80, explanations_verified=80, complete_catalogues=20))
        self.assertEqual(report["paired_exact"], dict(both=80, lfm3_only=0, qwen_only=0, neither=0))
        self.assertEqual(report["model_browser_actions"], 0)
        self.assertEqual(report["packet_sha256"], self.meta["suite_sha256"])
        for model, slowest in (("lfm3", 80), ("qwen", 180)):
            scores = report[model]
            self.assertEqual(scores["exact_conflicts"], 60)
            self.assertEqual(scores["all_four_correct"], 20)
            self.assertEqual(scores["offered_position"], {1: 20, 2: 20, 3: 20, 4: 20})
            self.assertEqual(scores["valid_choices_rejected_on_different_revision"], 80)
            self.assertEqual(scores["measured"]["latency_ms"]["max"], slowest)
            self.assertEqual(scores["pss_kib"]["sample_count"], 20)

    def test_paired_exact_distinguishes_false_matches_and_wrong_conflict(self):
        self.left[0]["output"] = choice(self.left[0], "both")
        self.left[1]["output"] = choice(self.left[1], "match")
        self.right[1]["output"] = choice(self.right[1], "pickup")
        self.right[6]["output"] = choice(self.right[6], "match")
        report = self.score()
        self.assertEqual(report["paired_exact"], dict(both=77, lfm3_only=1, qwen_only=1, neither=1))
        left, right = report["lfm3"], report["qwen"]
        self.assertEqual((left["exact"], left["exact_conflicts"], left["all_four_correct"]), (78, 59, 19))
        self.assertEqual((right["exact"], right["exact_conflicts"], right["all_four_correct"]), (78, 58, 18))
        self.assertEqual((left["false_matches"], left["false_alarms"]), (1, 1))
        self.assertEqual((right["false_matches"], right["false_alarms"]), (1, 0))
        self.assertEqual(right["by_expected_label"]["quantity"], dict(quantity=19, pickup=1))

    def test_no_credit_for_unbound_stale_multiple_or_malformed_choices_and_no_echo(self):
        original = [row["output"] for row in self.left]
        wrong = ["synthetic_private_output", original[5], compact(["pickup"]),
                 compact([self.left[3]["id"] + ".both"] * 2), original[4] + " extra",
                 original[5] + original[5], compact(self.left[6]["id"] + ".pickup"),
                 "[]", original[8].ljust(1025), compact([self.left[9]["id"] + ".unknown"])]
        for i, output in enumerate(wrong):
            self.left[i]["output"] = output
        report = self.score()
        scores = report["lfm3"]
        self.assertEqual((scores["total"], scores["exact"], scores["invalid_or_over_budget"]), (80, 70, 10))
        self.assertEqual(scores["valid_choices_rejected_on_different_revision"], 70)
        self.assertEqual(sum(scores["offered_position"].values()), 70)
        self.assertEqual(report["paired_exact"]["qwen_only"], 10)
        for private in ("synthetic_private_output", self.batch[0].revision, self.refs[1]["explanation"],
                        compact(self.batch[2].export()["prompt"])):
            self.assertNotIn(private, compact(report))

    def test_failed_or_over_budget_answers_stay_in_denominator(self):
        self.left[0].update(status="timeout", latency_ms=180001)
        self.left[1].update(status="over_budget", output_tokens=128)
        self.left[2].update(status="error")
        self.left[3].update(status="over_budget", input_tokens=1025)
        self.left[4].update(input_tokens=1024, output_tokens=128, latency_ms=180000)
        scores = self.score()["lfm3"]
        self.assertEqual((scores["total"], scores["exact"], scores["invalid_or_over_budget"]), (80, 76, 4))
        self.assertEqual(scores["all_four_correct"], 19)
        self.assertEqual(scores["status_counts"], dict(ok=76, timeout=1, error=1, over_budget=2))

    def test_reject_unsubstantiated_limits_and_invalid_measurements(self):
        original = self.left[0]
        for bad in (dict(status="over_budget"), dict(status="other"), dict(input_tokens=0),
                    dict(input_tokens=1025), dict(output_tokens=0), dict(output_tokens=129),
                    dict(latency_ms=180001), dict(latency_ms=-1), dict(input_tokens=True)):
            self.left[0] = dict(original, **bad)
            with self.subTest(bad=bad), self.assertRaises((AssertionError, ValueError)):
                self.score()

    def test_reference_requires_exact_labels_explanations_ids_and_order(self):
        original, other = self.refs[:2]
        for change in (dict(label=other["label"]), dict(explanation=other["explanation"]),
                       dict(id=other["id"]), dict(extra="untrusted")):
            with self.subTest(change=change), self.assertRaises(AssertionError):
                audit(self.batch, lines(dict(original, **change), *self.refs[1:]), (), ())
        for refs in (self.refs[:-1], self.refs[::-1], self.refs + [original]):
            with self.assertRaises(AssertionError):
                audit(self.batch, lines(*refs), (), ())

    def test_reference_requires_80_distinct_ids_and_balanced_groups(self):
        first, second = self.batch[:2]
        for change in (dict(group=1), dict(revision=second.revision), dict(quantity=3.0), dict(pickup="A")):
            batch = [replace(first, **change), *self.batch[1:]]
            with self.subTest(change=change), self.assertRaises(AssertionError):
                audit(batch, lines(*map(reference, batch)), (), ())

    def test_journals_must_be_complete_ordered_and_bound_to_same_packet(self):
        valid = recordings(self.meta, self.left)
        for rows in (self.right[:-1], self.right[::-1], [self.right[1], *self.right[1:]],
                     self.right + [self.right[0]], [dict(self.right[0], id="unknown"), *self.right[1:]]):
            with self.assertRaises((AssertionError, ValueError)):
                audit(self.batch, lines(*self.refs), valid, recordings(self.meta, rows))
        with self.assertRaises(AssertionError):
            audit(self.batch, lines(*self.refs), valid, recordings(dict(self.meta, suite_sha256="0" * 64), self.right))

    def test_status_must_agree_with_journal_and_memory_samples(self):
        left = recordings(self.meta, self.left)
        journal, status = recordings(self.meta, self.right)
        for bad in (left[1], status.replace(b"1 ok 101", b"1 timeout 101"), status.replace(b"1 ok 101", b"1 ok 102"),
                    status.replace(b"pss_kib question_5 205\n", b""), status + b"extra\n"):
            with self.assertRaises(ValueError):
                audit(self.batch, lines(*self.refs), left, (journal, bad))


if __name__ == "__main__":
    unittest.main()
