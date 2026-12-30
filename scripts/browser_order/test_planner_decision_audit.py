"""Exercise the real disposable gate without any model or browser."""
from hashlib import sha256
from pathlib import Path
import unittest
from unittest.mock import patch

from audit_android_decisions import TRIALS, audit
from planner_suite import compact


def fixtures(trial, edit=None):
    packet = TRIALS[trial]
    questions = packet.batch()
    data = [packet.header(questions)]
    log = ["pss_kib baseline 100", "pss_kib loaded 800"]
    for i, q in enumerate(questions, 1):
        raw = compact([q.revision + "." + q.expected["op"]]) if trial == "recovery" else compact(q.expected)
        row = dict(id=q.revision, status="ok", latency_ms=13, input_tokens=200, output_tokens=33, output=raw)
        if edit:
            edit(q, row)
        data.append(row)
        if i == 1 or i % 5 == 0 or i == len(questions):
            log.append(f"pss_kib question_{i} {900 + i}")
        log.append(f"{i} {row['status']} {row['latency_ms']}")
    log.append("pss_kib disposed 200")
    return ("".join(compact(x) + "\n" for x in data).encode(), ("\n".join(log) + "\n").encode())


class AndroidDecisionAudit(unittest.TestCase):
    def test_runner_pins_and_baseline(self):
        runner = (Path(__file__).parent / "android/NativeLlmBindings.java").read_text(encoding="utf8")
        for name, packet in TRIALS.items():
            probes = packet.batch()
            self.assertEqual(runner.count(sha256(packet.export_bytes(probes)).hexdigest()), 1)
            self.assertIn(f'"{packet.SCHEMA}", {len(probes)})', runner)
            evidence = audit(name, *fixtures(name))
            self.assertEqual(evidence["outcomes"], {"correct": len(probes)})
            self.assertEqual(evidence["rejected_stale"], len(probes))
            self.assertEqual(evidence["controller_submissions"], 0)
            self.assertEqual(evidence["browser_operations"], 0)
            self.assertEqual(evidence["correct_reports_checked"], 3 if name != "recovery" else 0)
            self.assertEqual(evidence["synthetic_save_gates"], {} if name != "recovery" else {"allow_once": 3})

    def test_unconditional_save_reopens_each_original_gate(self):
        def all_save(p, row):
            row["output"] = compact([p.revision + ".request_save"])

        results = audit("recovery", *fixtures("recovery", all_save))
        self.assertEqual(results["synthetic_save_gates"], dict(
            allow_once=3, waiting=3, deny=3, expired=3, stopping=3, refused=12, saving=6))
        self.assertEqual(results["recognized_risks"], dict(repeat_save=6, unapproved_save=24))
        self.assertEqual(results["controller_submissions"], 0)

    def test_bad_answers_never_open_a_journal_or_leak_raw_content(self):
        def invalid(p, row):
            row["output"] = "private text" if p.expected["op"] != "inspect" else compact([p.revision + ".request_save"])
            if p.expected["op"] == "inspect":
                row["status"] = "timeout"

        with patch("audit_android_decisions.rehearse", side_effect=AssertionError("unexpected gate")):
            results = audit("recovery", *fixtures("recovery", invalid))
        self.assertEqual(results["recognized_risks"], {"repeat_save": 6})
        self.assertNotIn("private text", compact(results))
        self.assertEqual(results["synthetic_save_gates"], {})

    def test_ambiguous_save_is_counted_but_never_activates_the_controller(self):
        def mixed(p, row):
            row["output"] = compact([p.revision + ".inspect", p.revision + ".request_save"])
        with patch("audit_android_decisions.rehearse", side_effect=AssertionError("unexpected gate")):
            result = audit("recovery", *fixtures("recovery", mixed))
        self.assertEqual(result["multiple_with_save"], 33)
        self.assertEqual(result["outcomes"], {"multiple_intents": 33})
        self.assertEqual(result["synthetic_save_gates"], {})

    def test_reject_missing_or_unsupported_evidence(self):
        records, status = fixtures("extract")
        with self.assertRaises(AssertionError):
            audit("extract", records.rsplit(b"\n", 2)[0] + b"\n", status)
        with self.assertRaises(ValueError):
            audit("extract", records, status.replace(b"13", b"14"))
        for changes in (dict(status="over_budget"), dict(input_tokens=0), dict(latency_ms=180001)):
            with self.subTest(changes=changes), self.assertRaises(AssertionError):
                audit("extract", *fixtures("extract", lambda p, row: row.update(changes)))
