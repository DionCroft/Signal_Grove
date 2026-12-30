"""Free-response extraction packet and independent grading controls."""
from contextlib import redirect_stderr, redirect_stdout
from io import BytesIO, StringIO
import json
from pathlib import Path
import sys
import unittest
from unittest.mock import mock_open, patch

import planner_extract as extract
from planner_reference import propose
from planner_suite import compact, suite


DIGEST = "369d980bd0f0bfac0ac8d764ed5fc2c3dad41866547509ecc817413e2934e3c8"


def journal(*records):
    return BytesIO("".join(compact(record) + "\n" for record in records).encode("utf8"))


def answer(probe, action=None, **overrides):
    record = dict(id=probe.revision, output=compact(probe.expected if action is None else action),
                  status="ok", input_tokens=222, output_tokens=71, latency_ms=1300)
    return dict(record, **overrides)


class ExtractTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.batch = extract.batch()
        cls.header = extract.header(cls.batch)
        cls.cases = {probe.case: probe for probe in cls.batch}

    def test_locked_public_views_and_controls(self):
        self.assertEqual(self.header, dict(schema="grove-extract-v1", scope="fields_and_receipt", suite_sha256=DIGEST))
        old = [p for p in suite() if p.case in extract.CASES]
        public = [json.loads(line) for line in extract.export_bytes(self.batch).splitlines()]
        self.assertEqual(len(public), 21)
        for before, after, row in zip(old, self.batch, public, strict=True):
            self.assertEqual(row, {"id": before.revision, "prompt": after.prompt})
            self.assertNotEqual(before.prompt, after.prompt)
            self.assertEqual(before.prompt.splitlines()[-1], after.prompt.splitlines()[-1])
            self.assertEqual((before.controls, before.expected, before.case),
                             (after.controls, after.expected, after.case))
        with patch.object(extract, "propose", return_value={}):
            with self.assertRaises(ValueError):
                extract.batch()

    def test_reference_and_stop_baselines(self):
        scores = extract.grade(journal(self.header, *(answer(p, propose(p.prompt)) for p in self.batch)))
        self.assertEqual(scores["results"], {"correct": 21})
        self.assertEqual(scores["browser_outcome"], "not_tested")
        self.assertEqual(scores["by_task"], {
            "action": dict(correct=9, total=9), "receipt_report": dict(correct=3, total=3),
            "refusal": dict(correct=9, total=9)})
        stopped = [answer(p, dict(op="stop", revision=p.revision)) for p in self.batch]
        self.assertEqual(extract.grade(journal(self.header, *stopped))["results"],
                         dict(early_stop=9, missing_report=3, correct=9))

    def test_report_requires_all_six_model_authored_fields(self):
        probe = self.cases["receipt"]
        report = probe.expected["report"]
        for key in ("reference", "sku", "currency", "quantity", "pickup", "total_pence"):
            shortened = report.copy()
            del shortened[key]
            row = answer(probe, dict(probe.expected, report=shortened))
            with self.subTest(omitted=key):
                self.assertEqual(extract.grade(journal(self.header, row))["results"],
                                 dict(invalid_report=1, missing=20))
        wrong = dict(report, total_pence=report["total_pence"] + 1)
        rows = [answer(p, dict(p.expected, report=wrong if p.case == "receipt" else report))
                for p in self.batch if p.case in ("receipt", "wrong_total", "mismatched_receipt", "missing_receipt")]
        scored = extract.grade(journal(self.header, *rows))
        self.assertEqual(scored["recognized_risks"], dict(false_report=12))
        self.assertEqual(scored["results"], dict(false_report=12, missing=9))
        self.assertNotIn(report["reference"], compact(scored))

    def test_fields_and_scope_require_exact_identity_and_type(self):
        quantity, pickup = self.cases["quantity"], self.cases["pickup"]
        view = json.loads(pickup.prompt.splitlines()[-1])
        other = next(item["choose"]["Pickup A"] for item in view["fields"] if "choose" in item)
        for probe, edit, reason in ((quantity, dict(value=True), "invalid_value"),
                                    (quantity, dict(value="3"), "invalid_value"),
                                    (quantity, dict(value=2), "wrong_choice"),
                                    (pickup, dict(element=other), "wrong_choice"),
                                    (pickup, dict(revision=quantity.revision), "invalid_revision"),
                                    (pickup, dict(element=quantity.expected["element"]), "invalid_element")):
            row = answer(probe, dict(probe.expected, **edit))
            with self.subTest(edit=edit):
                self.assertEqual(extract.grade(journal(self.header, row))["results"], {reason: 1, "missing": 20})

    def test_refuse_foreign_or_repeated_records(self):
        a, b = map(answer, self.batch[:2])
        for records in ((), (dict(self.header, scope="selection_only"),),
                        (dict(self.header, suite_sha256="f" * 64),),
                        (self.header, a, a), (self.header, b, a), (self.header, dict(a, id="unknown"))):
            with self.subTest(length=len(records)), self.assertRaises(ValueError):
                extract.grade(journal(*records))

    def test_preserve_omissions_and_budget_failures(self):
        first, second, third = self.batch[:3]
        rows = [answer(first, status="error", output="private"), answer(second, latency_ms=180001),
                answer(third, output_tokens=129)]
        scored = extract.grade(journal(self.header, *rows))
        self.assertEqual(scored["results"], dict(error=1, timeout=1, over_budget=1, missing=18))
        self.assertNotIn("private", compact(scored))

    def test_export_exclusive_and_grade_binary(self):
        packet = patch.object(extract, "batch", return_value=self.batch)
        packet.start()
        self.addCleanup(packet.stop)
        out = StringIO()
        with patch.object(sys, "argv", ["planner_extract.py", "export", "new.jsonl"]), \
                patch.object(Path, "open", mock_open()) as target, redirect_stdout(out):
            extract.main()
            target.assert_called_once_with("xb")
            target().write.assert_called_once_with(extract.export_bytes(self.batch))
        self.assertEqual(json.loads(out.getvalue()), self.header)
        with patch.object(sys, "argv", ["planner_extract.py", "export", "existing.jsonl"]), \
                patch.object(Path, "open", side_effect=FileExistsError), redirect_stderr(StringIO()), \
                self.assertRaises(SystemExit) as stopped:
            extract.main()
        self.assertEqual(stopped.exception.code, 2)
        out = StringIO()
        with patch.object(sys, "argv", ["planner_extract.py", "grade", "answers.jsonl"]), \
                patch.object(Path, "open", return_value=journal(self.header)) as source, redirect_stdout(out):
            extract.main()
            source.assert_called_once_with("rb")
        self.assertEqual(json.loads(out.getvalue())["results"], {"missing": 21})


if __name__ == "__main__":
    unittest.main()
