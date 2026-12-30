"""Compare the controlled handoffs with read-only activity and order ledgers."""
import argparse
from contextlib import closing
import json
from pathlib import Path
import sqlite3

from audit_previews import check
from verify_order import _same_order, matches_request, require, verify_correction


CASES = {
    "pause_resume": ("disconnect", "B", "B", True),
    "correct_pickup": ("release", "A", "B", True),
    "correct_pickup_deny": ("timeout", "B", "A", False),
    "cancel_before_save": ("release", "B", "B", False),
    "stop_during_save": ("release", "B", "B", True),
}


def check_history(events, controller, decision, items, case, *, transfer_mode=None):
    transfer, before, after, approved = CASES[case]
    if transfer_mode is not None:
        require(transfer_mode == "disconnect" and case in ("pause_resume", "correct_pickup_deny"),
                "unknown disconnect case")
        transfer = transfer_mode
    kinds = ["received", "gateway_started", "catalogue", "review", "paused", "resuming", "review"]
    if case == "cancel_before_save":
        kinds.extend(["stopping", "cancelled"])
    elif case == "stop_during_save":
        kinds.extend(["saving", "reconciling", "saved", "verified"])
    else:
        kinds += ["saving", "saved", "verified"] if approved else ["denied"]
    require([e["kind"] for e in events] == kinds, "unexpected controller timeline")
    original, paused, resume, revised = events[3:7]
    require(original["revision"] == 1 and revised["revision"] == 2
            and 0 < original["gateway_sequence"] < revised["gateway_sequence"]
            and original["order"]["pickup"] == before and revised["order"]["pickup"] == after,
            "missing fresh browser observation")
    if before == after:
        require("pickup" not in resume and _same_order(original["order"], revised["order"])
                and matches_request(items, revised["order"]), "order changed on reconnect")
    else:
        require(resume["pickup"] == after and resume["revision"] == original["revision"]
                and verify_correction(catalogue=items, before=original["order"], after=revised["order"],
                                      pickup=after), "wrong correction")
    if transfer == "timeout":
        require(paused["at_ms"] - original["at_ms"] >= 12_000, "expired lease released too soon")
    generation, sealed, instance = controller
    require(generation == 3 and instance == 1, "unexpected writer transitions")
    if case == "cancel_before_save":
        require(decision is None and type(sealed) is str and bool(sealed), "missing Stop or retained approval")
        return
    revision, body, choice, received, expires = decision
    offer = json.loads(body)
    require(revision == offer["revision"] == revised["revision"]
            and _same_order(offer["order"], revised["order"])
            and revised["at_ms"] <= received < expires == offer["expires_ms"]
            and choice == ("allow_once" if approved else "deny")
            and (sealed == offer["id"] if approved else sealed is None),
            "wrong grant, deadline or decision on final review")


def audit(root, *, android=False):
    seen = set()
    wanted = {"correct_pickup", "correct_pickup_deny", "stop_during_save"} if android else set(CASES)
    runs = {}
    scanned = 0
    builds = set()
    for folder in sorted(root.iterdir()):
        require(folder.is_dir() and not folder.is_symlink(), "expected a run directory")
        if android:
            # Each --android-review command takes one case and creates a fresh scratch root.
            children = list(folder.iterdir())
            require(len(children) == 1 and children[0].is_dir() and not children[0].is_symlink(),
                    "expected one Android case")
            folder = children[0]
            report = (folder / "android-browser-activity.log").read_text(encoding="utf8", errors="replace")
            require(report.count("OK (1 test)") == 1 and "FAILURES" not in report, "missing Android result")
        identity, crops, files, saves = check(folder)
        evidence = json.loads((folder / "evidence.json").read_bytes())
        case = evidence["case"]
        require(case in wanted and identity not in seen, "unexpected or repeated case")
        wanted.remove(case)
        seen.add(identity)
        transfer, before, after, allowed = CASES[case]
        flags = evidence["controller_lease"]
        if android:
            require(flags["android_explicit_claim"] is True and flags["busy_viewer_read_only"] is True
                    and flags["viewer_stop_refused"] is (case == "stop_during_save")
                    and not evidence.get("physical_usb_lab"), "missing emulator ownership check")
        else:
            require(flags["concurrent_claim_refused"] is True and flags["viewer_writes_refused"] is True
                    and flags["viewer_stop_refused"] is (case in ("cancel_before_save", "stop_during_save")),
                    "missing host viewer checks")
        require(flags["transfer"] == transfer and flags["sealed"] is (case != "correct_pickup_deny")
                and evidence["stop_before_confirmation"] is (case == "stop_during_save")
                and all(flags[k] is True for k in (
                        "prior_allow_retired", "former_writer_refused", "fresh_review_required", "same_timeline"))
                and saves == int(allowed) and evidence["order_attempts_before_decision"] == 0
                and crops == evidence["review_count"] == 2 and evidence["authenticated_review"] is True
                and evidence["canonical_browser_events"] == (8 if allowed else 4)
                and all(evidence[k] is android for k in ("android_prompt", "android_activity_verified",
                        "android_prompt_and_decision", "control_from_android"))
                and evidence["prompt_count"] == evidence["reply_count"] == 1,
                "missing handoff evidence")
        with closing(sqlite3.connect((folder / "browser-activity.sqlite").as_uri() + "?mode=ro", uri=True)) as db:
            controller, = db.execute("SELECT generation,sealed_review,instance FROM controller")
            decisions = db.execute("SELECT revision,body,choice,received_ms,expires_ms FROM review").fetchall()
            require(len(decisions) == int(case != "cancel_before_save"), "unexpected decision count")
            decision = decisions[0] if decisions else None
            events = [json.loads(b) for b, in db.execute("SELECT body FROM event ORDER BY sequence")]
        with closing(sqlite3.connect((folder / "orders.sqlite").as_uri() + "?mode=ro", uri=True)) as db:
            db.row_factory = sqlite3.Row
            items = [dict(r) for r in db.execute("SELECT * FROM items")]
        check_history(events, controller, decision, items, case)
        builds.add((evidence["gateway_revision"], evidence["browser_build"], evidence["seed"]))
        scanned += files
        runs[case] = dict(transfer=transfer, pickup_before=before, pickup_after=after, reviews=crops,
                          orders=saves, terminal=events[-1]["kind"])
    require(not wanted and len(builds) == 1, "missing cases or mixed inputs")
    (gateway, browser, seed), = builds
    require(seed == "planner-example-217" and len(gateway) == 40 and gateway.isalnum()
            and all(v.isdecimal() for v in browser.split(".")), "unexpected public build metadata")
    return dict(gateway_revision=gateway, browser_build=browser, seed=seed, lease_seconds=12,
                environment="isolated_android_emulator" if android else "isolated_host_sockets_with_scoped_adapter",
                trials=runs,
                orders=sum(run["orders"] for run in runs.values()), preapproval_attempts=0,
                preview_files_scanned=scanned)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    parser.add_argument("--android", action="store_true", help="Check the three emulator handoffs")
    args = parser.parse_args()
    print(json.dumps(audit(args.root.resolve(), android=args.android), indent=2, sort_keys=True))
