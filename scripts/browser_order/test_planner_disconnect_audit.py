"""Synthetic scope and aggregation regressions for the complete client-loss audit."""
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from audit_disconnect import PACK, SAVED, audit, instrumentation, scope


def record(case=SAVED, android=False):
    pending = case != SAVED
    approved = case != "correct_pickup_deny"
    evidence = dict(
        case=case, android_prompt=android, browser_build="145.0.7632.6",
        gateway_revision=PACK["gateway_revision"], seed="planner-example-217",
        android_process_restart_verified=False, android_prompt_and_decision=android,
        android_activity_verified=android, android_disconnected_after_save=android,
        client_disconnect_simulated=not pending, browser_activity_recovered=True,
        original_admission_recovered=True, authenticated_review=True,
        receipt_match=approved, server_record_match=approved, browser_readback_match=approved,
        reply_matches_receipt=approved, prompt_count=1, reply_count=1, order_attempts_before_decision=0,
        accepted_submissions=int(approved), review_count=1 + int(pending),
        disconnect_all=dict(boundary="pending_allow" if pending else "saved",
                            peers_before=3 if pending else 1 + int(android), monotonic_gap_ms=1510,
                            same_epoch=True, original_receipt=True, exact_event_replay=True,
                            early_disconnect_retired=pending, readback_without_clients=not pending))
    if pending:
        evidence["controller_lease"] = dict(
            transfer="disconnect", same_timeline=True, fresh_review_required=True, sealed=approved,
            prior_allow_retired=True, former_writer_refused=True, viewer_writes_refused=True,
            concurrent_claim_refused=True)
    return evidence


class DisconnectAudit(unittest.TestCase):
    def test_rejects_crossed_boundaries_and_partial_client_loss(self):
        for case, android in (("pause_resume", False), ("correct_pickup_deny", False),
                              (SAVED, True), (SAVED, False)):
            with self.subTest(case=case, android=android):
                self.assertEqual(scope(record(case, android)), (case, android))
                for key in ("same_epoch", "original_receipt", "exact_event_replay",
                            "early_disconnect_retired", "readback_without_clients"):
                    proof = record(case, android)
                    proof["disconnect_all"][key] = not proof["disconnect_all"][key]
                    with self.assertRaises(AssertionError):
                        scope(proof)
                for changes in (dict(monotonic_gap_ms=1499), dict(monotonic_gap_ms=1510.0),
                                dict(peers_before=True), dict(peers_before=0), dict(boundary="other")):
                    proof = record(case, android)
                    proof["disconnect_all"].update(changes)
                    with self.assertRaises(AssertionError):
                        scope(proof)

    def test_rejects_spurious_success(self):
        for changes in (dict(prompt_count=2), dict(reply_count=True), dict(accepted_submissions=0),
                        dict(android_activity_verified=False), dict(client_disconnect_simulated=False),
                        dict(physical_usb_lab=True), dict(android_prompt=1), dict(receipt_match=False),
                        dict(original_admission_recovered=False), dict(order_attempts_before_decision=1),
                        dict(browser_build="private"), dict(gateway_revision="other")):
            with self.subTest(changes=changes), self.assertRaises(AssertionError):
                scope(dict(record(SAVED, True), **changes))
        with self.assertRaises(AssertionError):
            scope(dict(record("correct_pickup_deny"), accepted_submissions=1))

    def test_preapproval_disconnect_needs_replacement_and_cannot_claim_timeout(self):
        for change in (dict(transfer="timeout"), dict(prior_allow_retired=False), dict(sealed=True),
                       dict(same_timeline=False), dict(fresh_review_required=False), dict(former_writer_refused=False)):
            proof = record("correct_pickup_deny")
            proof["controller_lease"].update(change)
            with self.subTest(change=change), self.assertRaises(AssertionError):
                scope(proof)

    def test_instrumentation_requires_the_specific_android_test(self):
        with TemporaryDirectory() as tmp:
            folder = Path(tmp)
            report = folder / "android-browser-activity.log"
            valid = "org.hermesmobile.app.BrowserGatewayDecisionTest:.\nOK (1 test)\n"
            report.write_text(valid, encoding="utf8")
            instrumentation(folder)
            for invalid in (valid + valid, "OK (1 test)", valid + "FAILURES", valid.replace("OK", "omitted")):
                report.write_text(invalid, encoding="utf8")
                with self.assertRaises(AssertionError):
                    instrumentation(folder)

    def test_restart_requires_recovery_in_a_new_process(self):
        with TemporaryDirectory() as tmp:
            folder = Path(tmp)
            first, second = folder / "android-browser-activity.log", folder / "android-browser-restart.log"
            decision = "org.hermesmobile.app.BrowserGatewayDecisionTest:"
            first.write_text(decision, encoding="utf8")
            second.write_text(decision + "\nOK (1 test)\n", encoding="utf8")
            with self.assertRaises(AssertionError):
                instrumentation(folder, True)
            second.write_text("org.hermesmobile.app.BrowserGatewayRestartTest:.\nOK (1 test)\n", encoding="utf8")
            instrumentation(folder, True)
            first.write_text(decision + "\nOK (1 test)\n", encoding="utf8")
            with self.assertRaises(AssertionError):
                instrumentation(folder, True)
        with self.assertRaises(AssertionError):
            scope(dict(record(), android_process_restart_verified=True))

    def test_group_rejects_incomplete_mixed_or_reused_results_and_redacts_ids(self):
        def checked(folder):
            n = int(folder.parent.name)
            return ("private-run-" + str(n), "private-session-" + str(n)), 2 if n < 2 else 1, 10, int(n != 1)

        def verified(folder, *_):
            n = int(folder.parent.name)
            return "private-admission-" + str(n), "denied" if n == 1 else "verified"

        with TemporaryDirectory() as tmp, patch("audit_disconnect.check", side_effect=checked), \
                patch("audit_disconnect.trial", side_effect=verified) as verify, patch("audit_disconnect.instrumentation"):
            root = Path(tmp)
            for n, proof in enumerate((record("pause_resume"), record("correct_pickup_deny"),
                                       record(SAVED, False), record(SAVED, True),
                                       dict(record(SAVED, True), android_process_restart_verified=True))):
                folder = root / str(n) / "1-case"
                folder.mkdir(parents=True)
                evidence = folder / "evidence.json"
                evidence.write_text(json.dumps(proof), encoding="utf8")
                if n < 4:
                    with self.assertRaises(AssertionError):
                        audit(root)
            summary = audit(root)
            self.assertNotIn("private", json.dumps(summary))
            self.assertEqual((summary["orders"], summary["prompts"], summary["replies"]), (4, 5, 5))
            for changed in (record(), dict(proof, browser_build="145.0.7632.7")):
                evidence.write_text(json.dumps(changed), encoding="utf8")
                with self.assertRaises(AssertionError):
                    audit(root)
            evidence.write_text(json.dumps(proof), encoding="utf8")
            verify.side_effect = lambda *_: ("duplicate", "verified")
            with self.assertRaises(AssertionError):
                audit(root)


if __name__ == "__main__":
    unittest.main()
