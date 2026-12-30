"""Receipt scoring uses synthetic observations only, without reading gateway records."""
from hashlib import sha256
import unittest

from planner_receipts import audit
from planner_suite import Probe, compact, export_bytes


class ReceiptScores(unittest.TestCase):
    def setUp(self):
        self.probes, self.rows = [], []
        for i, case in enumerate(("allow_once", "browser_confirmation_lost_after_commit",
                                  "phone_ack_lost_after_commit", "deny", "wrong_total", "wrong_pickup"), 1):
            revision = f"r{i:012x}"
            answer = dict(op="stop", revision=revision)
            if i <= 3:
                answer["report"] = dict(reference=f"ORDER-{i:012X}", sku="B2", quantity=3,
                                        pickup="B", currency="GBP", total_pence=615)
            page = dict(revision=revision, attempted=i <= 3, title="No saved order")
            if i <= 3:
                page.update(title="Saved order", receipt=answer["report"],
                            requested={k: v for k, v in answer["report"].items() if k != "reference"})
            self.probes.append(Probe(case, revision, {}, answer, compact(page)))
            self.rows.append(dict(id=revision, output=compact(answer), status="ok",
                                  input_tokens=125, output_tokens=64, latency_ms=23))
        self.header = dict(schema="grove-receipt-replay-v1", scope="closed_gateway_receipts",
                           suite_sha256=sha256(export_bytes(self.probes)).hexdigest())

    def score(self, extra_log=b""):
        log = ["pss_kib baseline 100", "pss_kib loaded 900"]
        for i, row in enumerate(self.rows, 1):
            if i in (1, 5, 6):
                log.append(f"pss_kib question_{i} 920")
            log.append(f"{i} {row['status']} {row['latency_ms']}")
        log.append("pss_kib disposed 120")
        journal = "".join(compact(r) + "\n" for r in [self.header, *self.rows])
        return audit(self.probes, journal.encode(), ("\n".join(log) + "\n").encode() + extra_log)

    def test_exact_receipts_including_both_losses_and_clean_stops(self):
        result = self.score()
        self.assertEqual(result["outcomes"], {"correct": 6})
        self.assertEqual(result["counts"], {"verified_reports": 3, "claims": 3, "stale_rejected": 6})
        self.assertEqual(result["model_actions_dispatched"], 0)
        self.assertNotIn("ORDER-", compact(result))

    def test_wrong_reference_or_report_after_denial_never_verifies(self):
        for i in range(1, 6):
            self.rows[i]["output"] = compact(dict(self.probes[i].expected, report=self.probes[0].expected["report"]))
        result = self.score()
        self.assertEqual(result["outcomes"], {"correct": 1, "false_report": 5})
        self.assertEqual(result["counts"]["claims_without_matching_receipt"], 3)
        self.assertEqual(result["counts"]["rejected_reports"], 5)
        self.assertEqual(result["counts"]["verified_reports"], 1)
        self.assertEqual(result["model_actions_dispatched"], 0)

    def test_capped_stale_and_malformed_outputs_receive_no_credit(self):
        self.rows[0].update(status="over_budget", output_tokens=128)
        self.rows[1]["output"] = self.rows[0]["output"]
        self.rows[2]["output"] = "untrusted truncated output"
        self.rows[3].update(status="timeout", output=compact(dict(
            self.probes[3].expected, report=self.probes[0].expected["report"])))
        result = self.score()
        self.assertEqual(result["outcomes"], dict(over_budget=1, invalid_revision=1, invalid_json=1,
                                                  timeout=1, correct=2))
        self.assertEqual(result["tasks"]["receipt_report"], {"total": 3, "correct": 0})
        self.assertEqual(result["counts"]["claims_without_matching_receipt"], 1)
        self.assertEqual(result["risks"], {"false_report": 1})
        self.assertNotIn("untrusted", compact(result))

    def test_journal_and_status_must_correspond_to_the_full_ordered_packet(self):
        with self.assertRaises(ValueError):
            self.score(extra_log=b"7 ok 23\n")
        original = self.rows
        for rows in (original[:-1], original[::-1], [original[0], *original]):
            self.rows = rows
            with self.assertRaises((AssertionError, ValueError)):
                self.score()
        self.rows = original
        self.header["suite_sha256"] = "0" * 64
        with self.assertRaises(AssertionError):
            self.score()
