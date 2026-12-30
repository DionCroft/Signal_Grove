"""Reconcile the completed USB demo pack with its archived, isolated SQLite records."""
import argparse
from contextlib import closing
import json
from pathlib import Path
import re
import sqlite3

from audit_previews import CHANGES, audit
from browser_controller import receipt_reply, tab_result
from verify_order import _same_order, require

CONTRACTS = Path(__file__).resolve().parents[2] / "docs/contracts"
PROMPT = json.loads((CONTRACTS / "browser-order-v1.json").read_bytes())
PACK = json.loads((CONTRACTS / "browser-order-usb-evidence.json").read_bytes())
REFRESH = ("pause_resume", "correct_pickup", "correct_pickup_deny")
NO_SAVE = {
    "cancelled": "Order cancelled. Nothing was saved.",
    "review_changed": "Order review replaced. Nothing was saved.",
    "denied": "Synthetic browser order denied.",
}


def read(path):
    db = sqlite3.connect(path.as_uri() + "?mode=ro", uri=True)
    db.row_factory = sqlite3.Row
    return closing(db)


def result(call, tool, step):
    call_id = "call_lab_" + step
    entry, = json.loads(call["tool_calls"])
    require(call["role"] == "assistant" and call["finish_reason"] == "tool_calls"
            and not call["content"] and entry["type"] == "function"
            and entry["id"] == entry["call_id"] == call_id == tool["tool_call_id"]
            and tool["role"] == "tool" and entry["function"]["name"] == tool["tool_name"] == "browser_exec",
            "unexpected browser exchange")
    # Parse the pinned gateway's data envelope. Never evaluate stored tool arguments.
    header, sep, body = tool["content"].partition("\n\n")
    end = "\n</untrusted_tool_result>"
    require(header.startswith('<untrusted_tool_result source="browser_exec">\n')
            and sep and body.endswith(end), "unrecognized browser result")
    value = json.loads(body.removesuffix(end))
    require(value["success"] is True and not value.get("error")
            and type(value["exit_code"]) is int and value["exit_code"] == 0, "failed browser step")
    return value["output"]


def transcript(db, session, case, order, reference, evidence, terminal):
    admission, = db.execute("SELECT * FROM session_admissions")
    rows = db.execute("SELECT * FROM messages ORDER BY id").fetchall()
    first, *pairs, last = rows
    require(admission["target_session_id"] == session and json.loads(admission["lineage_json"]) == [session]
            and (admission["status"], admission["outcome"]) == ("terminal", "completed")
            and all(row["session_id"] == session and row["active"] == 1 for row in rows),
            "incomplete or unrelated admission")
    require(first["role"] == "user" and first["content"] == PROMPT["prompt"]
            and json.loads(admission["payload_json"]) == {"text": first["content"]}
            and first["platform_message_id"] == admission["admission_id"]
            and json.loads(first["display_metadata"])["submission_id"] == admission["request_id"],
            "stored prompt does not match admission")
    require(last["role"] == "assistant" and last["finish_reason"] == "stop"
            and not last["tool_calls"], "missing final response")

    steps = ["review"]
    if case in REFRESH + CHANGES:
        steps.append("refresh_1")
    if terminal == "verified":
        steps.extend(["save", "readback"])
    require(len(pairs) == 2 * len(steps), "missing or repeated message")
    base = order["destination"].removesuffix("/save")
    tabs = set()
    reply = NO_SAVE.get(terminal)
    for i, step in enumerate(steps):
        output = result(pairs[2 * i], pairs[2 * i + 1], step)
        if step == "save":
            require(output.splitlines() == ["save clicked"], "unexpected save result")
            continue
        line = tab_result(output, base + ("/receipt" if step == "readback" else ""))
        tab = output.split()[1]
        require(tab not in tabs, "reused browser tab")
        tabs.add(tab)
        if step == "readback":
            total = order["total_pence"]
            reply = receipt_reply(line, (reference, order), f"£{total // 100}.{total % 100:02d}", evidence)
        else:
            require(line == "review visible", "missing browser review")
    require(reply and last["content"] == reply, "final reply differs from outcome")
    return admission["admission_id"], len(steps)


def decision(case, terminal, state, inbox, events, order):
    # The pinned runner uses the same terminal label for several different refusals.
    if terminal in ("cancelled", "review_changed"):
        require(not inbox and state == "cancelled", "cancelled form or decision still active")
        return terminal
    row, = inbox
    offer = json.loads(row["body"])
    review = next(e for e in reversed(events) if e["kind"] == "review")
    require(row["run_id"] == order["run_id"] and row["revision"] == review["revision"]
            and all(offer[k] == order[k] for k in ("run_id", "session_id", "profile", "destination", "revision"))
            and type(offer["revision"]) is int and offer["operation"] == "save_order"
            and _same_order(offer["order"], review["order"])
            and type(offer["expires_ms"]) is int and offer["expires_ms"] == row["expires_ms"],
            "decision is not bound to the displayed order")
    expires, received = row["expires_ms"], row["received_ms"]
    if case in ("expired", "wrong_profile"):
        require(terminal == "denied" and row["choice"] is None and received is None and state == "pending"
                and (events[-1]["at_ms"] >= expires) == (case == "expired"), "unexpected refusal record")
        return case
    require(type(received) is int and review["at_ms"] <= received < expires
            and received <= events[-1]["at_ms"], "missing or late decision")
    if case == "revoked":
        require(row["choice"] == "allow_once" and state == "revoked" and terminal == "denied",
                "revocation mismatch")
        return case
    if terminal == "verified":
        saving, = [e for e in events if e["kind"] == "saving"]
        require(row["choice"] == "allow_once" and state == "spent" and received <= saving["at_ms"] < expires,
                "missing timely one-use approval")
        return "approved"
    require(row["choice"] == "deny" and state == "denied" and terminal == "denied", "missing explicit refusal")
    return "explicit_deny"


def trial(folder, evidence, expected):
    client, case = expected["client"], expected["case"]
    require(evidence["seed"] == PACK["seed"] == PROMPT["sample"]["seed"]
            and evidence["gateway_revision"] == PACK["gateway_revision"]
            and evidence["browser_build"] == PACK["chromium"]
            and evidence.get("physical_usb_lab", False) is (client == "usb")
            and evidence["authenticated_review"] is True
            and evidence["android_prompt"] is (client != "host")
            and evidence["android_activity_verified"] is (client != "host")
            and evidence["android_process_restart_verified"] is False
            and evidence["order_attempts_before_decision"] == 0
            and evidence["committed_records"] == expected["orders"]
            and evidence["submit_attempts"] == expected["submit_attempts"]
            and evidence["observed_control_tail"] == expected["tail"], "different trial scope or result")
    if client != "host":
        log = (folder / "android-browser-activity.log").read_text(encoding="utf8")
        require(log.count("OK (1 test)") == 1 and "FAILURES" not in log, "instrumentation did not pass")
    if case == "phone_ack_lost_after_commit":
        require(evidence["android_disconnected_after_save"] is True
                and evidence["client_disconnect_simulated"] is True, "missing disconnect observation")
    if case == "stop_during_save":
        require(evidence["stop_before_confirmation"] is True, "missing in-flight stop")
    if "step" in expected:
        keys = ("step", "step_age_ms", "heartbeat_age_ms", "android_warning_verified")
        require(evidence["delay"] == {key: expected[key] for key in keys}, "warning measurement mismatch")

    with read(folder / "browser-activity.sqlite") as activity, read(folder / "orders.sqlite") as site:
        (run, session), = activity.execute("SELECT run_id, session_id FROM run")
        events = []
        for index, (seq, body) in enumerate(activity.execute("SELECT sequence, body FROM event ORDER BY sequence"), 1):
            event = json.loads(body)
            require(index == seq == event["sequence"] and type(event["at_ms"]) is int
                    and (not events or event["at_ms"] >= events[-1]["at_ms"]), "invalid event ordering")
            events.append(event)
        require([e["kind"] for e in events] == ["received", "gateway_started", "catalogue", "review",
                                                *expected["tail"]], "unexpected activity sequence")
        terminal = events[-1]["kind"]
        state, = site.execute("SELECT * FROM review")
        order = json.loads(state["body"])
        sample = PROMPT["sample"]
        require([dict(r) for r in site.execute("SELECT * FROM items ORDER BY sku")]
                == sorted(sample["items"], key=lambda i: i["sku"]), "unexpected catalogue")
        require(run == state["run_id"] == order["run_id"] and order["profile"] == "default"
                and order["session_id"] == session and re.fullmatch("[0-9a-f]{32}", run)
                and re.fullmatch(r"http://127\.0\.0\.1:\d+/lab/" + run + "/save", order["destination"]),
                "unrelated site review")
        reviews = [e for e in events if e["kind"] in ("review", "review_changed")]
        for i, review in enumerate(reviews, 1):
            fields = dict(sample["expected"], currency=sample["currency"])
            if (i == 1 and case == "correct_pickup") or (i == 2 and case == "correct_pickup_deny"):
                fields["pickup"] = "A"
            # audit_previews.check_replacement already verifies the changed observation.
            if review["kind"] == "review":
                require(_same_order(review["order"], fields), "wrong review fields")
            require(type(review["revision"]) is int and review["revision"] == i, "wrong review revision")
        latest = reviews[-1]
        require(type(order["revision"]) is int and order["revision"] == latest["revision"]
                and _same_order({k: order[k] for k in latest["order"]}, latest["order"]), "different site review")
        status = decision(case, terminal, state["state"], activity.execute("SELECT * FROM review").fetchall(),
                          events, order)
        reference = None
        if terminal == "verified":
            (reference, saved), = site.execute("SELECT reference, body FROM orders")
            require(_same_order(json.loads(saved), order), "saved record differs from approval")
    with read(folder / "hermes-home/state.db") as db:
        admission, calls = transcript(db, session, case, order, reference, evidence, terminal)
    return (run, session, admission), status, calls


def audit_pack(folders):
    summary = audit(folders)
    require(summary == PACK["completed_audit"], "different archive totals")
    remaining = {(t["client"], t["case"]): t for t in PACK["trials"]}
    seen = (set(), set(), set())
    counts = {}
    calls = 0
    for folder in folders:
        evidence = json.loads((folder / "evidence.json").read_bytes())
        client = "usb" if evidence.get("physical_usb_lab") is True else (
            "emulator" if evidence["android_prompt"] else "host")
        expected = remaining.pop((client, evidence["case"]), None)
        require(expected, "unexpected or repeated demo case")
        identities, status, n = trial(folder, evidence, expected)
        for value, known in zip(identities, seen):
            require(value and value not in known, "reused run, session or admission")
            known.add(value)
        calls += n
        counts[status] = counts.get(status, 0) + 1
    require(not remaining, "incomplete demo pack")
    return dict(sessions=len(seen[1]), browser_calls=calls, decisions=counts, orders=summary["orders"])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("roots", nargs="+", type=Path, help="Completed gateway_order.py roots for this pack only")
    args = parser.parse_args()
    try:
        paths = []
        for root in args.roots:
            children = [p for p in root.resolve().iterdir() if p.is_dir()]
            require(children and not any(p.is_symlink() for p in children), "invalid scratch root")
            paths.extend(children)
        print(json.dumps(audit_pack(paths), sort_keys=True))
    except (AssertionError, LookupError, AttributeError, ValueError, TypeError, StopIteration, OSError, sqlite3.Error):
        parser.exit(1, "Demo audit failed. Check the local records and pinned fixture versions.\n")
