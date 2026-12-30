"""Audit complete client loss in the isolated order lab without contacting the gateway."""
import argparse
import json
from pathlib import Path
import re

from audit_controller_lease import check_history
from audit_demo import PACK, decision, read, transcript
from audit_previews import check
from disconnect_trial import MIN_MS, audit_gap
from verify_order import _same_order, matches_request, require


SAVED = "phone_ack_lost_after_commit"
CASES = {("pause_resume", False), ("correct_pickup_deny", False), (SAVED, False), (SAVED, True)}


def check_readback_window(db, window):
    # transcript() has already matched the complete prompt, tool IDs, order and receipt.
    rows = db.execute("SELECT role,timestamp,tool_call_id FROM messages ORDER BY id DESC LIMIT 3").fetchall()
    final, result, request = rows
    zero, checked = window
    require(result[2] == "call_lab_readback" and request[0] == final[0] == "assistant"
            and result[0] == "tool" and zero <= request[1] * 1000 <= result[1] * 1000 <= checked < final[1] * 1000,
            "receipt tool ran outside the disconnected interval")


def scope(evidence):
    case, android = evidence["case"], evidence["android_prompt"]
    require(type(android) is bool and (case, android) in CASES, "unexpected disconnect case")
    pending = case != SAVED
    approved = case != "correct_pickup_deny"
    restart = evidence["android_process_restart_verified"]
    gap = evidence["disconnect_all"]
    require(gap["boundary"] == ("pending_allow" if pending else "saved")
            and type(gap["peers_before"]) is int and gap["peers_before"] == (3 if pending else 1 + int(android))
            and type(gap["monotonic_gap_ms"]) is int and gap["monotonic_gap_ms"] >= MIN_MS
            and all(gap[key] is True for key in ("same_epoch", "original_receipt", "exact_event_replay"))
            and gap["readback_without_clients"] is (not pending)
            and gap["early_disconnect_retired"] is pending, "incomplete disconnect proof")
    require(evidence["gateway_revision"] == PACK["gateway_revision"] and evidence["seed"] == "planner-example-217"
            and re.fullmatch(r"[0-9]{1,4}(?:\.[0-9]{1,6}){3}", evidence["browser_build"])
            and not evidence.get("physical_usb_lab") and type(restart) is bool and (not restart or android)
            and all(evidence[key] is android for key in (
                "android_activity_verified", "android_prompt_and_decision", "android_disconnected_after_save"))
            and all(evidence[key] is True for key in (
                "original_admission_recovered", "browser_activity_recovered", "authenticated_review"))
            and all(evidence[key] is approved for key in (
                "reply_matches_receipt", "receipt_match", "server_record_match", "browser_readback_match"))
            and all(type(evidence[key]) is int and evidence[key] == count for key, count in (
                ("prompt_count", 1), ("reply_count", 1), ("order_attempts_before_decision", 0),
                ("accepted_submissions", int(approved)), ("review_count", 1 + int(pending)))),
            "wrong scope, prompt count or order outcome")
    if pending:
        lease = evidence["controller_lease"]
        require(lease["transfer"] == "disconnect" and lease["sealed"] is approved
                and all(lease[key] is True for key in (
                    "prior_allow_retired", "fresh_review_required", "same_timeline", "former_writer_refused",
                    "viewer_writes_refused", "concurrent_claim_refused")),
                "previous approval may have survived the disconnect")
    else:
        require(evidence["client_disconnect_simulated"] is True, "missing post-Save disconnect")
    return case, android


def trial(folder, evidence, identity, case):
    run, session = identity
    with read(folder / "browser-activity.sqlite") as activity, read(folder / "orders.sqlite") as site:
        events = []
        for index, (seq, raw) in enumerate(activity.execute("SELECT sequence,body FROM event ORDER BY sequence"), 1):
            event = json.loads(raw)
            require(seq == index == event["sequence"] and type(event["at_ms"]) is int
                    and (not events or events[-1]["at_ms"] <= event["at_ms"]), "invalid journal ordering")
            events.append(event)
        window = audit_gap(folder, evidence, events)
        require(evidence["observed_control_tail"] == [e["kind"] for e in events[4:]], "wrong replay tail")
        terminal = events[-1]["kind"]
        items = [dict(row) for row in site.execute("SELECT * FROM items")]
        inbox = activity.execute("SELECT * FROM review").fetchall()
        if case != SAVED:
            controller, = activity.execute("SELECT generation,sealed_review,instance FROM controller")
            vote, = activity.execute("SELECT revision,body,choice,received_ms,expires_ms FROM review")
            check_history(events, controller, vote, items, case, transfer_mode="disconnect")
        else:
            require([e["kind"] for e in events] == [
                "received", "gateway_started", "catalogue", "review", "saving", "saved", "verified"]
                and events[3]["revision"] == 1 and matches_request(items, events[3]["order"]),
                "unexpected saved order history")
        state, = site.execute("SELECT * FROM review")
        order = json.loads(state["body"])
        review = next(e for e in reversed(events) if e["kind"] == "review")
        require(run == state["run_id"] == order["run_id"] and order["session_id"] == session
                and order["profile"] == "default" and order["revision"] == review["revision"]
                and re.fullmatch(r"[a-f0-9]{32}", run)
                and re.fullmatch(r"http://127\.0\.0\.1:[0-9]+/lab/" + run + "/save", order["destination"])
                and _same_order({k: order[k] for k in review["order"]}, review["order"]),
                "wrong reviewed order or destination")
        decision(case, terminal, state["state"], inbox, events, order)
        reference = None
        if terminal == "verified":
            (reference, raw), = site.execute("SELECT reference,body FROM orders")
            require(_same_order(json.loads(raw), order), "ledger and reviewed order differ")
    with read(folder / "hermes-home/state.db") as db:
        admission, calls = transcript(db, session, case, order, reference, evidence, terminal)
        if case == SAVED:
            check_readback_window(db, window)
    require(evidence["canonical_browser_events"] == 2 * calls, "wrong tool count")
    return admission, terminal


def instrumentation(folder, restart=False):
    report = (folder / "android-browser-activity.log").read_text(encoding="utf8", errors="replace")
    require("org.hermesmobile.app.BrowserGatewayDecisionTest:" in report, "missing Android decision run")
    if restart:
        require("OK (1 test)" not in report, "first process completed instead of stopping")
        report = (folder / "android-browser-restart.log").read_text(encoding="utf8", errors="replace")
        require("org.hermesmobile.app.BrowserGatewayRestartTest:" in report, "missing Android recovery run")
    require(report.count("OK (1 test)") == 1 and "FAILURES" not in report, "missing Android result")


def audit(root):
    root = root.resolve(strict=True)
    remaining = {(case, android, False) for case, android in CASES} | {(SAVED, True, True)}
    seen = (set(), set(), set())
    trials = {}
    builds = set()
    for group in sorted(root.iterdir()):
        require(group.is_dir() and not group.is_symlink(), "expected case directory")
        folders = list(group.iterdir())
        require(len(folders) == 1 and folders[0].is_dir() and not folders[0].is_symlink(), "expected one trial")
        folder, = folders
        identity, crops, _, saves = check(folder)
        evidence = json.loads((folder / "evidence.json").read_bytes())
        case, android = scope(evidence)
        restart = evidence["android_process_restart_verified"]
        require((case, android, restart) in remaining, "duplicate case")
        remaining.remove((case, android, restart))
        if android:
            instrumentation(folder, restart)
        admission, terminal = trial(folder, evidence, identity, case)
        for ids, value in zip(seen, (*identity, admission)):
            require(value and value not in ids, "repeated run, session or admission")
            ids.add(value)
        builds.add(evidence["browser_build"])
        client = "emulator_restart" if restart else "emulator" if android else "host"
        trials[client + "_" + case] = dict(boundary=evidence["disconnect_all"]["boundary"],
                                          reviews=crops, orders=saves, terminal=terminal)
    require(not remaining and len(builds) == 1, "missing cases or mixed browser inputs")
    browser, = builds
    return dict(gateway_revision=PACK["gateway_revision"], browser_build=browser, seed="planner-example-217",
                minimum_required_gap_ms=MIN_MS, environment="isolated_gateway", trials=trials,
                orders=sum(item["orders"] for item in trials.values()), preapproval_attempts=0,
                prompts=len(trials), replies=len(trials))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    print(json.dumps(audit(parser.parse_args().root), indent=2, sort_keys=True))
