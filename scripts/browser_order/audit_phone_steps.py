"""Reconcile the closed Android review lab with the order ledger and actual gateway programs."""
import argparse
import json
from pathlib import Path
import re
import sqlite3

from android_usb import foreground_identity
from audit_demo import decision
from audit_disconnect import check_readback_window, instrumentation
from audit_guarded_steps import FORM, SPEC, read, verify_programs
from audit_previews import CHANGES, check
from disconnect_trial import audit_gap
from order_site import catalogue
from planner_action import strict_object
from verify_order import matches_request, require


PICKUP_EDITS = ("correct_pickup_allow", "correct_pickup_deny")
REFRESH = {**dict.fromkeys(PICKUP_EDITS, (3, "A")), "pause_resume": (3, "B"),
           "observed_quantity_change": (2, "B"), "observed_pickup_change": (3, "A"),
           "observed_revision_change": (3, "B")}
REFUSALS = ("expired", "wrong_profile", "revoked")
CLOSED = {"expired": "Order review expired. Nothing was saved.",
          "wrong_profile": "Order profile mismatch. Nothing was saved.",
          "revoked": "Order approval revoked. Nothing was saved.",
          "deny": "Synthetic browser order denied.", "correct_pickup_deny": "Synthetic browser order denied.",
          "cancel_before_save": "Order cancelled. Nothing was saved.",
          **dict.fromkeys(CHANGES, "Order review replaced. Nothing was saved.")}
APPROVED = ("allow_once", "phone_ack_lost_after_commit", "browser_confirmation_lost_after_commit",
            "pause_resume", "stop_during_save", "correct_pickup_allow")
PAGES = ("catalogue", "item_selected", "quantity_entered", "pickup_selected")


def exact(actual, expected):
    return json.dumps(actual, sort_keys=True, allow_nan=False) == json.dumps(expected, sort_keys=True, allow_nan=False)


def check_steps(events, records, identity, items, index):
    require(len(records) == len(PAGES) and [e["kind"] for e in events[:7]] ==
            ["received", "gateway_started", *PAGES, "review"], "unexpected phone preparation")
    revisions = set()
    cursor = 0
    for i, record in enumerate(records):
        sequence, run, sid, revision, observation, raw, consumed = record
        event = events[i + 2]
        page = event["page"]
        require(sequence == event["sequence"] == i + 3 and (run, sid) == identity
                and exact(json.loads(observation), event) and consumed == 1
                and revision == page["revision"] and re.fullmatch("r[0-9a-f]{12}", revision)
                and revision not in revisions, "different proposal, page or owner")
        revisions.add(revision)
        require(type(event["gateway_sequence"]) is int and cursor < event["gateway_sequence"],
                "reordered gateway program")
        cursor = event["gateway_sequence"]
        if not i:
            ids = [row["id"] for row in page["rows"]]
            require(len(ids) == len(set(ids)) == 4 and exact(page, dict(
                revision=revision, rows=[dict(item, id=key) for item, key in zip(items, ids, strict=True)])),
                "unexpected catalogue")
            element = ids[index]
        else:
            ids = page["controls"]
            require(type(ids) is list and len(ids) == len(set(ids)) == 3 and exact(page, dict(
                revision=revision, controls=ids, sku=items[index]["sku"],
                quantity=None if i == 1 else 3, pickup="B" if i == 3 else None)), "unexpected form")
            element = ids[i - 1]
        require(all(re.fullmatch("e[0-9a-f]{6}", key) for key in ids), "unexpected control")
        expected = dict(revision=revision, element=element, op=("choose", "fill", "choose", "request_review")[i])
        if i == 1:
            expected["value"] = 3
        require(exact(json.loads(raw), expected), "phone proposed a different operation")
    require(events[6]["gateway_sequence"] > cursor and matches_request(items, events[6]["order"]),
            "review does not match the original request")


def check_outcome(evidence, events):
    case = evidence["case"]
    saved = ["saving", "saved", "verified"]
    resumed = ["paused", "resuming", "review"]
    tails = {
        "deny": ["denied"],
        "cancel_before_save": ["stopping", "cancelled"],
        **{case: ["review_changed"] for case in CHANGES},
        "correct_pickup_allow": resumed + saved,
        "correct_pickup_deny": resumed + ["denied"],
        "pause_resume": resumed + saved,
        "stop_during_save": ["saving", "reconciling", "saved", "verified"],
    }
    refused = case in REFUSALS
    expected_tail = ["denied"] if refused else tails.get(case, saved)
    require([e["kind"] for e in events[7:]] == evidence["observed_control_tail"] == expected_tail,
            "unexpected activity after first review")
    require([i for i, e in enumerate(events) if "reason" in e] == ([7] if refused else []),
            "misplaced or missing closure reason")
    require(evidence["android_prompt_and_decision"] is
            (case not in ("cancel_before_save", *CHANGES, "expired", "wrong_profile")),
            "unexpected source of decision")
    if refused:
        state = "revoked" if case == "revoked" else "cancelled"
        require(events[-1]["reason"] == case and exact(evidence.get("refusal_replay"), dict(
            reconnected=True, hidden=True, late_choices_checked=2, site_state=state)),
            "missing or inconsistent closed review replay")
    else:
        require("refusal_replay" not in evidence, "unexpected refusal replay")
    if refused or case in CHANGES:
        require(all(evidence[k] is False for k in ("receipt_match", "server_record_match",
                                                   "browser_readback_match", "reply_matches_receipt"))
                and exact(evidence["accepted_submissions"], 0), "refused order claims a receipt")
    lost = case == "phone_ack_lost_after_commit"
    restart = evidence["android_process_restart_verified"]
    require(evidence["authenticated_review"] is True and evidence["browser_activity_recovered"] is True
            and evidence["client_disconnect_simulated"] is lost and evidence["android_disconnected_after_save"] is lost
            and evidence["browser_confirmation_lost"] is (case == "browser_confirmation_lost_after_commit")
            and evidence["stop_before_confirmation"] is (case == "stop_during_save")
            and evidence["control_from_android"] is (case in tails and case not in ("deny", *CHANGES))
            and type(restart) is bool and (lost or (not restart and "disconnect_all" not in evidence)),
            "missing or unexpected Android recovery or control")
    prior_time = prior_cursor = 0
    for e in events:
        require(type(e["at_ms"]) is int and e["at_ms"] >= prior_time, "misordered phone journal")
        prior_time = e["at_ms"]
        if e["kind"] in (*PAGES, "review", "review_changed", "saved", "verified"):
            require(type(e["gateway_sequence"]) is int and e["gateway_sequence"] > prior_cursor,
                    "misordered gateway journal")
            prior_cursor = e["gateway_sequence"]
    if case in ("pause_resume", *PICKUP_EDITS):
        resume = events[8]
        expected = events[6]["order"].copy()
        if case in PICKUP_EDITS:
            expected["pickup"] = "A"
            require(events[6]["order"]["pickup"] == "B" and resume.get("pickup") == "A"
                    and exact(resume.get("revision"), 1), "missing pickup change")
        else:
            require("pickup" not in resume and "revision" not in resume, "unexpected pickup change")
        require(exact(events[9]["order"], expected), "reopened review changed unexpectedly")


def check_approval(evidence, events, identity, inbox, state):
    run, sid = identity
    order = json.loads(state["body"])
    reviews = [e for e in events if e["kind"] in ("review", "review_changed")]
    latest = reviews[-1]
    require(exact([e["revision"] for e in reviews], list(range(1, len(reviews) + 1)))
            and exact(order["revision"], latest["revision"])
            and exact(evidence["confirmed_review_revision"], latest["revision"])
            and exact(evidence["confirmed_review_sequence"], latest["gateway_sequence"])
            and exact({k: order[k] for k in latest["order"]}, latest["order"])
            and state["run_id"] == order["run_id"] == run and order["session_id"] == sid
            and order["profile"] == "default" and re.fullmatch("[0-9a-f]{32}", run)
            and re.fullmatch(r"http://127\.0\.0\.1:[0-9]+/lab/" + run + "/save", order["destination"]),
            "site and latest Android review differ")
    case = evidence["case"]
    if case in REFUSALS or case == "correct_pickup_allow":
        require(len(inbox) == 1, "expected only the current review offer")
        if case in REFUSALS:
            require(state["expires"] is None, "withdrawn review still has a site grant")
        else:
            require(len(reviews) == 2 and latest["order"]["pickup"] == "A", "missing edited pickup approval")
        row = inbox[0]
        offer = json.loads(row["body"])
        expires = row["expires_ms"]
        require(type(expires) is int and latest["at_ms"] < expires
                and re.fullmatch("[0-9a-f]{32}", offer["id"]) and row["run_id"] == run
                and exact(row["revision"], latest["revision"])
                and exact(offer, dict(id=offer["id"], run_id=run, session_id=sid, profile="default",
                                      revision=latest["revision"], destination=order["destination"],
                                      order=latest["order"], operation="save_order", expires_ms=expires)),
                "current review and recorded offer differ")
    if case in ("expired", "wrong_profile"):
        # These cases retire the pending site review without recording an owner decision.
        require(state["state"] == "cancelled" and row["choice"] is None and row["received_ms"] is None
                and (events[-1]["at_ms"] >= expires) == (case == "expired"),
                "wrong withdrawal state, decision or expiration")
    else:
        decision(case, events[-1]["kind"], state["state"], inbox, events, order)
    return order["destination"]


def check_result(name, text, destination, final):
    header, sep, payload = text.partition("\n\n")
    end = "\n</untrusted_tool_result>"
    require(header.startswith('<untrusted_tool_result source="browser_exec">\n') and sep
            and payload.endswith(end), "missing browser result envelope")
    result = strict_object(payload.removesuffix(end), 4096)
    require(result.keys() == {"success", "exit_code", "output", "workspace"}
            and result["success"] is True and exact(result["exit_code"], 0), "failed browser tool")
    output = result["output"]
    if name in ("catalogue", "refresh_5", "readback"):
        tab, _, output = output.partition("\n")
        url = destination.removesuffix("/save") + ("/receipt" if name == "readback" else "")
        require(re.fullmatch(r"new_tab: [0-9a-fA-F]{32} " + re.escape(url), tab), "wrong browser tab")
    if name == "readback":
        expected = f"order_receipt: {final['reference']} {final['order']['total_pence']}"
    elif name == "save":
        expected = "save clicked"
    else:
        expected = ("review" if name == "refresh_5" else name) + " visible"
    require(output == expected + "\n", "unexpected browser tool output")


def check_foreground(evidence, expected):
    if expected is None:
        require("physical_usb_lab" not in evidence and "foreground_lab" not in evidence,
                "foreground records require an explicit transport and both APKs")
        return
    require(exact(evidence.get("foreground_lab"), expected)
            and evidence.get("physical_usb_lab") is (expected["transport"] == "usb")
            and evidence.get("android_process_restart_verified") is ("disconnect_all" in evidence)
            and ("disconnect_all" not in evidence or evidence.get("case") == "phone_ack_lost_after_commit"),
            "wrong Android transport, APK pair or restart evidence")


def audit_trial(folder, expected_lab=None):
    identity, _, scans, saves = check(folder)
    evidence = json.loads((folder / "evidence.json").read_bytes())
    check_foreground(evidence, expected_lab)
    case, seed = evidence["case"], evidence["seed"]
    require(case in (*CLOSED, *APPROVED) and saves == int(case in APPROVED), "unknown case or effect")
    require(evidence["android_prompt"] is True and evidence["android_activity_verified"] is True
            and evidence["order_attempts_before_decision"] == 0 and evidence["receipt_card"] == dict(
                reference_present=bool(saves), replay_matched=True, synthetic_conflict=False),
            "expected a completed Android calculator trial with an ordinary final reply")
    items = catalogue(seed)
    index, = [i for i, item in enumerate(items) if matches_request(items, dict(
        sku=item["sku"], quantity=3, pickup="B", currency="GBP",
        total_pence=item["unit_pence"] * 3 + item["shipping_pence"]))]
    selector = evidence["selector"]
    times = selector["proposal_wait_ms"]
    require(selector["source"] == "android_review_calculator" and selector["remote_inference"] is False
            and selector["proposals"] == len(times) == 4 and selector["selected_row"] == index
            and all(type(t) is int and 0 <= t < 25_000 for t in times)
            and selector["verified_steps"] == list(FORM), "unexpected controller evidence")
    with read(folder, "browser-activity.sqlite") as db:
        events = [json.loads(row[0]) for row in db.execute("SELECT body FROM event ORDER BY sequence")]
        records = db.execute("SELECT sequence,run_id,session_id,revision,observation,proposal,consumed "
                             "FROM phone_steps ORDER BY sequence").fetchall()
        db.row_factory = sqlite3.Row
        inbox = db.execute("SELECT * FROM review").fetchall()
    check_steps(events, records, identity, items, index)
    check_outcome(evidence, events)
    window = audit_gap(folder, evidence, events) if "disconnect_all" in evidence else None
    require([e["kind"] for e in events if "reference" in e] == ["verified"] * saves, "misplaced reference")
    with read(folder, "orders.sqlite") as db:
        db.row_factory = sqlite3.Row
        require(exact([dict(r) for r in db.execute("SELECT * FROM items ORDER BY rowid")], items),
                "unexpected fixture")
        state, = db.execute("SELECT * FROM review")
        destination = check_approval(evidence, events, identity, inbox, state)
        if saves:
            (reference,), = db.execute("SELECT reference FROM orders")
            require(re.fullmatch("ORDER-[0-9A-F]{12}", reference) and events[-1]["reference"] == reference,
                    "receipt mismatch")
            pence = events[-1]["order"]["total_pence"]
            answer = f"Saved {reference}. Total £{pence // 100}.{pence % 100:02d}."
        else:
            answer = CLOSED[case]
    names = ["catalogue", *FORM] + (["refresh_5"] if case in REFRESH else []) + (["save", "readback"] if saves else [])
    with read(folder, "hermes-home/state.db") as db:
        if window:
            check_readback_window(db, window)
        rows = db.execute("SELECT session_id, role, tool_calls, tool_name, tool_call_id, content "
                          "FROM messages ORDER BY id").fetchall()
    require(all(row[0] == identity[1] for row in rows)
            and [r[5] for r in rows if r[1] == "user"] == [SPEC["prompt"]]
            and [r[5] for r in rows if r[1] == "assistant" and r[5]] == [answer],
            "different chat, prompt or reply")
    verify_programs([r[2] for r in rows if r[2]], identity[0], index, names,
                    refresh=REFRESH.get(case), destination=destination)
    for name, text in zip(names, (r[5] for r in rows if r[1] == "tool"), strict=True):
        check_result(name, text, destination, events[-1])
    require([(r[3], r[4]) for r in rows if r[1] == "tool"] == [("browser_exec", "call_lab_" + n) for n in names]
            and evidence["canonical_browser_events"] == 2 * len(names)
            and evidence["deterministic_provider_requests"] == len(names) + 1, "different tool results")
    restart = evidence["android_process_restart_verified"]
    instrumentation(folder, restart)
    return identity, dict(case=case, seed=seed, selected_row=index, proposals=len(records),
                          browser_calls=len(names), orders=saves, restart=restart, files_scanned=scans)


def audit(folders, expected_lab=None):
    runs, sessions, trials = set(), set(), []
    for folder in folders:
        (run, sid), result = audit_trial(folder.resolve(strict=True), expected_lab)
        if expected_lab:
            result["foreground_lab"] = expected_lab
        require(run not in runs and sid not in sessions, "duplicate run or conversation")
        runs.add(run)
        sessions.add(sid)
        trials.append(result)
    return trials


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    pair = parser.add_mutually_exclusive_group()
    pair.add_argument("--emulator-lab-apks", type=Path, nargs=2, metavar=("APP", "TEST"))
    pair.add_argument("--usb-lab-apks", type=Path, nargs=2, metavar=("APP", "TEST"))
    parser.add_argument("folders", type=Path, nargs="+")
    args = parser.parse_args()
    paths = args.usb_lab_apks or args.emulator_lab_apks
    target = foreground_identity("usb" if args.usb_lab_apks else "emulator", *paths) if paths else None
    print(json.dumps(audit(args.folders, target), indent=2))
