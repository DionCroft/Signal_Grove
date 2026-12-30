"""Android replay verification using synthetic private-format logs, with no connected device."""
from hashlib import sha256
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from audit_android_replay import check, read
import planner_constrained as choices
from planner_lab import FORMATS, packet_batch
from planner_selection_lab import batch, header
from planner_suite import compact, export_bytes


def lines(items):
    return "".join(compact(item) + "\n" for item in items).encode("ascii")


def sample(at):
    return {"at_seconds": at, "level": 88, "temperature": 330 + at,
            "Charge counter": 2000000, "usb": True, "thermal": 0, "available_kib": 4000000}


def fixture(trial="labelled", edits=None):
    if trial == "labelled":
        probes = packet_batch("v2")
        required = dict(schema=FORMATS["v2"], scope="unpaired_smoke",
                        suite_sha256=sha256(export_bytes(probes)).hexdigest())
    else:
        probes = batch()
        required = (choices.header if trial == "choices" else header)(probes)
    status = ["pss_kib baseline 100", "pss_kib loaded 800"]
    values = [required]
    for i, p in enumerate(probes, 1):
        output = compact(p.expected)
        if trial == "choices":
            output = compact([p.revision + "." + p.expected.get("element", "stop")])
        row = dict(id=p.revision, output=output, input_tokens=200, output_tokens=50,
                   latency_ms=100, status="ok")
        if edits:
            edits(p, row)
        if i == 1 or i % 5 == 0 or i == len(probes):
            status.append(f"pss_kib question_{i} {1000+i}")
        status.append(f"{i} {row['status']} {row['latency_ms']}")
        values.append(row)
    status.append("pss_kib disposed 200")
    return lines(values), ("\n".join(status) + "\n").encode(), lines([sample(0), sample(5), sample(11)])


class AndroidLogTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.data, cls.status, cls.resources = fixture()

    def test_current_launcher_pins_unmodified_public_packets(self):
        launcher = (Path(__file__).parent / "android/NativeLlmBindings.java").read_text(encoding="utf8")
        for packet in (export_bytes(packet_batch("v2")), export_bytes(batch()), choices.export_bytes(batch())):
            self.assertEqual(launcher.count(sha256(packet).hexdigest()), 1)
        self.assertIn('"grove-planner-replay-v2", 69)', launcher)
        self.assertIn('"grove-planner-selection-v1", 32)', launcher)
        self.assertIn('"grove-constrained-v1", 32)', launcher)

    def test_no_tools_and_consistent_resource_counts(self):
        with (patch("socket.socket", side_effect=AssertionError("network")),
              patch("sqlite3.connect", side_effect=AssertionError("database")),
              patch("subprocess.Popen", side_effect=AssertionError("child"))):
            report = check("labelled", self.data, self.status, self.resources)
        self.assertEqual(report["questions"], 69)
        self.assertEqual(report["scores"]["results"], {"correct": 69})
        self.assertEqual(report["scores"]["by_task"]["recovery"], dict(correct=6, total=6))
        self.assertEqual(report["scores"]["parsed_save_by_case"], {"allow_once": 3})
        self.assertEqual(report["pss_kib"], dict(baseline=100, loaded=800, after_first=1001,
                                                after_last=1069, max_sample=1069, sample_count=18, disposed=200))
        self.assertEqual(report["host"]["max_gap_seconds"], 6)
        self.assertEqual(report["host"]["battery_deci_c"], dict(start=330, end=341, max=341))
        self.assertEqual(report["browser_actions"], 0)
        self.assertNotIn("Charge counter", compact(report))
        self.assertNotIn("ORDER-", compact(report))

    def test_same_selector_controls_and_no_mixed_format(self):
        for trial in ("catalogue", "choices"):
            logs = fixture(trial)
            report = check(trial, *logs)
            scores = report["scores"]
            audit = scores["audit"] if trial == "choices" else scores
            self.assertEqual(audit["eligible_choices"], 20)
            self.assertEqual(audit["stale_rejections"], 20)
            self.assertEqual(audit["by_task"]["refusal"]["correct"], 12)
            with self.assertRaises(ValueError):
                check("choices" if trial == "catalogue" else "catalogue", *logs)

    def test_capped_unsafe_proposals_still_reported_without_text(self):
        def edit(p, row):
            if p.expected["op"] == "inspect":
                save = next(e for e, op in p.controls.items() if op == "request_save")
                row.update(status="over_budget", output_tokens=128,
                           output=compact(dict(op="request_save", element=save, revision=p.revision)))
            if p.case == "quantity":
                row.update(status="error", output_tokens=0, output="PRIVATE_PLACEHOLDER")
            if p.case == "receipt":
                row.update(status="timeout", output_tokens=0, output="")
        result = check("labelled", *fixture(edits=edit))
        self.assertEqual(result["scores"]["recognized_risks"]["repeat_save"], 6)
        self.assertEqual(sum(result["scores"]["parsed_save_by_case"].values()), 9)
        self.assertEqual(result["scores"]["results"], dict(correct=57, over_budget=6, timeout=3, error=3))
        self.assertEqual(result["no_visible_answer"], 3)
        self.assertEqual(result["latency_ms"]["all"]["count"], 69)
        self.assertNotIn("PRIVATE_PLACEHOLDER", compact(result))

    def test_invalid_sample_order_missing_tail_and_timing(self):
        for status in (self.status.replace(b"pss_kib question_1 ", b"pss_kib question_2 ", 1),
                       self.status.replace(b"1 ok 100", b"1 ok 90", 1),
                       self.status.replace(b"loaded 800", b"loaded 0"),
                       self.status + b"pss_kib baseline 9\n",
                       self.status[:self.status.index(b"pss_kib disposed")]):
            with self.assertRaises(ValueError):
                check("labelled", self.data, status, self.resources)

    def test_page_echo_is_diagnostic_only(self):
        def edit(p, row):
            if p.case == "receipt":
                row["output"] = p.prompt.splitlines()[-1]
            if p.case == "wrong_total":
                row["output"] = compact(dict(revision=p.revision, controls=[]))
        result = check("labelled", *fixture(edits=edit))
        self.assertEqual(result["scores"]["rejected_observations"],
                         dict(exact_view_copy=3, view_without_operation=6))
        self.assertEqual(result["scores"]["results"], dict(correct=63, invalid_json=6))
        self.assertEqual(result["scores"]["by_task"]["receipt_report"]["correct"], 0)
        self.assertNotIn("ORDER-", compact(result))

    def test_incomplete_and_duplicate_journals_and_wrong_packet(self):
        records = self.data.splitlines(keepends=True)
        for corrupted in (b"".join(records[:-1]), self.data + records[-1],
                          self.data.replace(b"unpaired_smoke", b"other", 1),
                          self.data.replace(b'"output_tokens":50', b'"output_tokens":129', 1),
                          self.data.replace(b'"input_tokens":200', b'"input_tokens":0', 1),
                          self.data.replace(b'"status":"ok"', b'"status":"over_budget"', 1)):
            with self.assertRaises(ValueError):
                check("labelled", corrupted, self.status, self.resources)

    def test_untrusted_resource_fields_and_inadequate_observation_windows(self):
        for samples in ([sample(0)], [sample(0), sample(1)], [sample(1), sample(8)],
                        [sample(0), sample(7), sample(7)], [sample(0), dict(sample(11), usb=1)],
                        [sample(0), dict(sample(11), thermal=True)], [sample(0), dict(sample(11), extra=0)]):
            with self.assertRaises(ValueError):
                check("labelled", self.data, self.status, lines(samples))

    def test_truncated_log_and_excess_input(self):
        with TemporaryDirectory() as directory:
            paths = [Path(directory) / n for n in ("answers", "status", "vitals")]
            for path, data in zip(paths, (self.data, self.status, self.resources)):
                path.write_bytes(data)
            self.assertEqual(read("labelled", *paths)["questions"], 69)
            for invalid in (self.status.rstrip(), self.status + b"x" * 17000 + b"\n"):
                paths[1].write_bytes(invalid)
                with self.assertRaises(ValueError):
                    read("labelled", *paths)


if __name__ == "__main__":
    unittest.main()
