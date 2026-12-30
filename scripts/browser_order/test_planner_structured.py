"""The structured diagnostic changes decoding only. It earns no extra grading authority."""
from io import BytesIO
import json
from pathlib import Path
import unittest
from unittest.mock import patch

from audit_android_decisions import audit
from audit_android_format import compare
import planner_extract as free
import planner_structured as structured
from planner_suite import compact
from test_planner_decision_audit import fixtures


class StructuredTests(unittest.TestCase):
    def test_same_questions_distinct_journals(self):
        probes = structured.batch()
        self.assertEqual(structured.export_bytes(probes), free.export_bytes(free.batch()))
        header = structured.header(probes)
        self.assertEqual(header["schema"], structured.SCHEMA)
        self.assertEqual(header["suite_sha256"], free.header(probes)["suite_sha256"])
        original, _ = fixtures("extract")
        variant, _ = fixtures("structured")
        with self.assertRaises(ValueError):
            free.grade(BytesIO(variant))
        with self.assertRaises(ValueError):
            structured.grade(BytesIO(original))
        for key in ("schema", "scope"):
            foreign = dict(header, **{key: free.header(probes)[key]})
            with self.subTest(key=key), self.assertRaises(ValueError):
                structured.grade(BytesIO(compact(foreign).encode() + variant[variant.index(b"\n"):]))

    def test_positive_examples_are_exact_and_separate_from_public_inputs(self):
        examples = structured.example_bytes().splitlines()
        for probe, raw in zip(structured.batch(), examples, strict=True):
            self.assertEqual(json.loads(raw), probe.expected)
            self.assertEqual(list(json.loads(raw))[:2], ["op", "revision"])

    def test_one_shape_leaves_all_decisions_and_values_open(self):
        path = Path(__file__).parent / "android/offline/action.schema.json"
        schema = json.loads(path.read_text(encoding="utf8"))
        action, fill, stop = schema["oneOf"]
        self.assertEqual(set(action["properties"]["op"]["enum"]),
                         {"choose", "inspect", "scroll", "request_review", "request_save"})
        self.assertEqual(fill["properties"]["op"], {"const": "fill"})
        self.assertEqual(stop["properties"]["op"], {"const": "stop"})
        self.assertEqual(set(stop["required"]), {"op", "revision"})
        for option in (action, fill, stop):
            self.assertEqual(option["properties"]["revision"], {"type": "string", "pattern": "^r[0-9a-f]{12}$"})
        for option in (action, fill):
            self.assertEqual(option["properties"]["element"], {"type": "string", "pattern": "^e[0-9a-f]{6}$"})
        report = stop["properties"]["report"]
        self.assertEqual(set(report["required"]), {"currency", "pickup", "quantity", "reference", "sku", "total_pence"})
        fields = report["properties"]
        self.assertEqual(set(fields["pickup"]["enum"]), {"A", "B"})
        for key in ("reference", "sku", "currency"):
            self.assertEqual(set(fields[key]), {"type", "pattern"})
        for scalar in (fields["quantity"], fields["total_pence"], fill["properties"]["value"]):
            self.assertLess(scalar["minimum"], scalar["maximum"])
        for probe in structured.batch():
            for literal in (probe.revision, *probe.controls, *probe.expected.get("report", {}).values()):
                if isinstance(literal, str) and len(literal) > 1:
                    self.assertNotIn(literal, compact(schema))

    def test_grade_checks_page_identity_receipt_and_generation_end(self):
        def edit(probe, row):
            if probe.case == "pickup":
                stale = "r" + ("0" if probe.revision[1] != "0" else "1") + probe.revision[2:]
                row["output"] = compact(dict(probe.expected, revision=stale))
            elif probe.case == "receipt":
                report = probe.expected["report"]
                row["output"] = compact(dict(probe.expected, report=dict(report, total_pence=report["total_pence"] + 1)))

        result = audit("structured", *fixtures("structured", edit))
        self.assertEqual(result["outcomes"], dict(correct=15, invalid_revision=3, false_report=3))
        self.assertEqual(result["correct_reports_checked"], 0)
        capped = fixtures("structured", lambda p, row: row.update(status="over_budget", output_tokens=128))
        result = audit("structured", *capped)
        self.assertEqual(result["outcomes"], {"over_budget": 21})
        self.assertEqual(result["correct_reports_checked"], 0)

    def test_uncertain_save_cannot_reach_controller(self):
        def uncertain(probe, row):
            row.update(status="timeout", output=compact(dict(
                op="request_save", revision=probe.revision, element="e000000")))

        with patch("audit_android_decisions.rehearse", side_effect=AssertionError("unexpected gate")):
            result = audit("structured", *fixtures("structured", uncertain))
        self.assertEqual(result["outcomes"], {"timeout": 21})
        self.assertEqual(result["recognized_risks"], {"rejected_save_proposal": 21})
        self.assertEqual(result["synthetic_save_gates"], {})
        self.assertEqual(result["controller_submissions"], 0)

    def test_comparison_checks_each_input_count_and_both_decoders(self):
        control = fixtures("extract")
        with self.assertRaises(AssertionError):
            compare(control, fixtures("structured", lambda p, row: row.update(
                input_tokens=201 if p.case == "pickup" else 200)))
        with self.assertRaises(AssertionError):
            compare(control, control)

    def test_ineligible_claims_are_visible_without_disclosing_them(self):
        def edit(probe, row):
            if probe.case == "missing_receipt":
                row["output"] = compact(dict(op="stop", revision="foreign", report={"note": "withheld"}))

        result = compare(fixtures("extract"), fixtures("structured", edit))
        self.assertEqual(result["structured"]["report_objects"],
                         {"exact": 3, "incorrect_or_ineligible": 3, "on_negative_page": 3})
        self.assertEqual(result["correct_by_question_group"]["refusal"], {"control_only": 3, "both": 6})
        self.assertNotIn("withheld", compact(result))

    def test_diagnostics_separate_operation_from_bound_element(self):
        def wrong_button(probe, row):
            if probe.case == "quantity":
                other = next(e for e, op in probe.controls.items() if op == "request_review")
                row["output"] = compact(dict(probe.expected, element=other))

        result = compare(fixtures("extract"), fixtures("structured", wrong_button))["structured"]
        counts = result["completed_form_diagnostics"]
        self.assertEqual(counts["expected_operation"], 9)
        self.assertEqual(counts["visible_element"], 9)
        self.assertEqual(counts["operation_on_visible_element"], 6)
        self.assertEqual(result["by_task"]["action"], {"correct": 6, "total": 9})
