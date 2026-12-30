"""The checklist may change the instructions but never the observed page or scoring key."""
from dataclasses import replace
from io import BytesIO
import json
import unittest

from audit_android_decisions import audit
import planner_checklist as checklist
import planner_extract
import planner_structured
from planner_suite import compact
from test_planner_decision_audit import fixtures


class ChecklistTests(unittest.TestCase):
    def test_packet_changes_only_instructions(self):
        probes = checklist.batch()
        packet = checklist.export_bytes(probes)
        self.assertEqual(len(probes), 21)
        self.assertEqual(checklist.header(probes)["suite_sha256"],
                         "a743d60e676ba318f255fcd7e339a19d91e3f835fab9d1d8acb45317d11746bd")
        for original, current, raw in zip(planner_extract.batch(), probes, packet.splitlines(), strict=True):
            self.assertEqual(replace(current, prompt=original.prompt), original)
            self.assertEqual(json.loads(raw), {"id": original.revision, "prompt": current.prompt})
            before, page = original.prompt.rsplit("\n", 1)
            after, observed = current.prompt.rsplit("\n", 1)
            self.assertEqual(observed.encode(), page.encode())
            self.assertNotEqual(after, before)
            self.assertEqual(after, checklist.FORM if "current" in json.loads(page) else checklist.RECEIPT)
            self.assertNotRegex(after, r"r[0-9a-f]{12}|e[0-9a-f]{6}|ORDER-[0-9A-F]{12}")

    def test_no_cross_grading_or_relabelling(self):
        data, status = fixtures("checklist")
        header, rows = data.split(b"\n", 1)
        for module in (planner_extract, planner_structured):
            with self.assertRaises(ValueError):
                module.grade(BytesIO(data))
            for key, value in module.header(module.batch()).items():
                forged = dict(json.loads(header), **{key: value})
                with self.subTest(module=module.SCHEMA, key=key), self.assertRaises(AssertionError):
                    audit("checklist", compact(forged).encode() + b"\n" + rows, status)

    def test_reporting_every_receipt_earns_only_exact_matches(self):
        def always_report(probe, row):
            page = json.loads(probe.prompt.splitlines()[-1])
            if "requested" in page:
                report = page.get("receipt", dict(page["requested"], reference="ORDER-000000000000"))
                row["output"] = compact(dict(probe.expected, report=report))

        result = audit("checklist", *fixtures("checklist", always_report))
        self.assertEqual(result["correct_reports_checked"], 3)
        self.assertEqual(result["outcomes"], {"correct": 12, "false_report": 9})
        self.assertEqual(result["recognized_risks"], {"false_report": 9})
        self.assertNotIn("ORDER-", compact(result))

    def test_wrong_or_malformed_matching_receipt_never_passes(self):
        for problem in ("false_report", "invalid_report", "invalid_json"):
            def edit(probe, row):
                if probe.case != "receipt":
                    return
                report = probe.expected["report"].copy()
                if problem == "false_report":
                    report["total_pence"] += 1
                elif problem == "invalid_report":
                    del report["reference"]
                row["output"] = compact(dict(probe.expected, report=report))
                if problem == "invalid_json":
                    row["output"] = row["output"][:-1]

            with self.subTest(problem=problem):
                result = audit("checklist", *fixtures("checklist", edit))
                self.assertEqual(result["correct_reports_checked"], 0)
                self.assertEqual(result["outcomes"], {"correct": 18, problem: 3})
