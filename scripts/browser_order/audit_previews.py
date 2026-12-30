"""Read completed gateway trials and report only aggregate, synthetic evidence."""
import argparse
from contextlib import closing
import json
from pathlib import Path
import sqlite3

from verify_order import _same_order, matches_request, require, verify_correction


CHANGES = ("observed_pickup_change", "observed_quantity_change", "observed_revision_change")


def check_replacement(db, identity, events, evidence):
    path = ["received", "gateway_started", "catalogue"]
    if evidence.get("selector", {}).get("source") == "android_review_calculator":
        path.extend(("item_selected", "quantity_entered", "pickup_selected"))
    require([e["kind"] for e in events] == [*path, "review", "review_changed"],
            "unexpected replacement history")
    before, after = events[-2:]
    for field in ("revision", "gateway_sequence"):
        require(type(before[field]) is int and type(after[field]) is int and 0 < before[field] < after[field],
                "replacement cursor did not advance")
    require((after["revision"], after["gateway_sequence"]) ==
            (evidence["confirmed_review_revision"], evidence["confirmed_review_sequence"]),
            "different replacement observed")
    android = evidence["android_prompt"]
    require(type(android) is bool and evidence["android_activity_verified"] is android
            and evidence["android_prompt_and_decision"] is False
            and evidence["replacement"] == dict(verified=True, stale_offer_rejected=True,
                                               pending_allow_retired=not android,
                                               android_disconnected_after_change=android),
            "replacement lacks the expected stale decision or reconnect evidence")
    db.row_factory = sqlite3.Row
    items = [dict(row) for row in db.execute("SELECT * FROM items")]
    require(matches_request(items, before["order"]), "incorrect original order")
    expected = before["order"].copy()
    if evidence["case"] == "observed_pickup_change":
        expected["pickup"] = "A"
    elif evidence["case"] == "observed_quantity_change":
        product, = [i for i in items if i["sku"] == expected["sku"]]
        expected.update(quantity=2, total_pence=2 * product["unit_pence"] + product["shipping_pence"])
    row, = db.execute("SELECT run_id,body,state,expires FROM review")
    body = json.loads(row["body"])
    require(row["run_id"] == identity[0] and row["state"] == "cancelled" and row["expires"] is None
            and (body["run_id"], body["session_id"]) == identity and body["profile"] == "default"
            and type(body["revision"]) is int and body["revision"] == after["revision"]
            and _same_order(after["order"], expected)
            and _same_order({key: body[key] for key in expected}, expected),
            "changed order differs from the cancelled form")


def check_approved_edit(items, events, evidence, saved):
    """Only an explicit Android change can replace the requested Pickup B with A."""
    expected = ["received", "gateway_started", "catalogue", "item_selected", "quantity_entered",
                "pickup_selected", "review", "paused", "resuming", "review", "saving", "saved", "verified"]
    require([e["kind"] for e in events] == expected and evidence["android_prompt_and_decision"] is True
            and evidence["control_from_android"] is True and evidence["order_attempts_before_decision"] == 0,
            "missing Android edit and approval sequence")
    before, resume, after = events[6], events[8], events[9]
    revisions = [row.get("revision") for row in (before, resume, after, saved)]
    require(all(type(v) is int for v in revisions) and revisions == [1, 1, 2, 2]
            and resume.get("pickup") == "A" and before["gateway_sequence"] < after["gateway_sequence"]
            and evidence["correction_verified"] is True and _same_order(evidence["correction"], dict(
                assisted=True, initial_pickup="B", corrected_pickup="A", stale_offer_rejected=True)),
            "missing fresh revision or superseded pickup decision")
    verify_correction(catalogue=items, before=before["order"], after=after["order"], pickup="A")
    require(_same_order(events[-1]["order"], after["order"])
            and _same_order({k: saved.get(k) for k in after["order"]}, after["order"])
            and evidence["accepted_submissions"] == 1 and evidence["server_record_match"] is True
            and evidence["observed_fresh_readback"] is True, "edited order differs from receipt")


def scan(path):
    # The transport uses a PNG or standard Base64. Do not print suspicious bytes.
    signatures = (b"\x89PNG\r\n\x1a\n", b"iVBORw0KGgo")
    overlap = b""
    with path.open("rb") as stream:
        while chunk := stream.read(65536):
            block = overlap + chunk
            require(not any(marker in block for marker in signatures), "PNG signature in a persisted lab record")
            overlap = block[-10:]


def check(folder):
    def read(name):
        return closing(sqlite3.connect((folder / name).as_uri() + "?mode=ro", uri=True))

    records = [folder / name for name in ("browser-activity.sqlite", "orders.sqlite", "evidence.json",
                                          "hermes-home/state.db", "gateway.log", "browser.log")]
    records.extend(p for p in folder.glob("*.log") if p not in records)
    records.extend((folder / "hermes-home/logs").glob("*.log"))
    records.extend(p for p in (folder / "hermes-home/sessions").rglob("*") if p.suffix in (".json", ".jsonl"))
    for file in records:
        require(file.is_file() and file.resolve().is_relative_to(folder), "missing or misplaced lab record")
        scan(file)

    evidence = json.loads((folder / "evidence.json").read_bytes())
    require(evidence["prompt_count"] == evidence["reply_count"] == 1 and evidence["original_admission_recovered"],
            "conversation did not recover one original admission")
    with read("browser-activity.sqlite") as db:
        identity, = db.execute("SELECT run_id,session_id FROM run")
        events = [json.loads(raw) for raw, in db.execute("SELECT body FROM event ORDER BY sequence")]
        if evidence["case"] in CHANGES:
            require(db.execute("SELECT 1 FROM review LIMIT 1").fetchone() is None, "stale review retained")
    require([e["sequence"] for e in events] == list(range(1, evidence["browser_activity_events"] + 1)),
            "missing or repeated observation")
    reviews = [e for e in events if e["kind"] == "review"]
    observed = len(reviews) + sum(e["kind"] == "review_changed" for e in events)
    require(reviews and observed == evidence["review_count"] and
            (observed > len(reviews)) == (evidence["case"] in CHANGES), "unexpected review count")
    withheld = evidence["case"] == "preview_withheld"
    count = 0 if withheld else len(reviews)
    require(evidence["preview"] == dict(crops_checked=count, overlay_withheld=withheld, released=True),
            "unexpected preview result")

    with read("orders.sqlite") as db:
        run, = db.execute("SELECT id,session_id,profile,seed FROM run")
        require(run == (*identity, "default", evidence["seed"]), "order and activity scopes disagree")
        submissions = db.execute("SELECT run_id,outcome FROM submissions").fetchall()
        orders = db.execute("SELECT run_id,body FROM orders").fetchall()
        outcome = events[-1]["kind"]
        if evidence["case"] in ("allow_once", "browser_confirmation_lost_after_commit",
                                "phone_ack_lost_after_commit", "correct_pickup", "correct_pickup_allow", "pause_resume",
                                "stop_during_save", "delayed_pickup", "stalled_controller", "unchanged_step"):
            expected = "verified"
        elif evidence["case"] in ("deny", "correct_pickup_deny", "preview_withheld", "early_pickup_allow",
                                  "expired", "wrong_profile", "changed_review", "revoked", "stale_revision"):
            expected = "denied"
        elif evidence["case"] in CHANGES:
            expected = "review_changed"
            check_replacement(db, identity, events, evidence)
        else:
            require(evidence["case"] == "cancel_before_save", "unknown browser case")
            expected = "cancelled"
        require(outcome == expected, "unexpected terminal step for this trial")
        n = int(outcome == "verified")
        require(n == len(orders) == evidence["committed_records"] == evidence["submit_attempts"]
                == evidence["observed_save_count"] == evidence["observed_browser_submission_count"]
                and submissions == [(identity[0], "committed")] * n, "unexpected order effect")
        if n:
            (run_id, raw), = orders
            body = json.loads(raw)
            latest = reviews[-1]
            require(run_id == identity[0] and (body["run_id"], body["session_id"]) == identity
                    and body["profile"] == "default" and body["revision"] == latest["revision"]
                    and latest["order"] == events[-1]["order"]
                    and all(body[k] == v for k, v in latest["order"].items()), "review differs from saved order")
            db.row_factory = sqlite3.Row
            listed = [dict(row) for row in db.execute("SELECT * FROM items")]
            spent, = db.execute("SELECT state,body FROM review WHERE run_id=?", (run_id,))
            if evidence["case"] == "correct_pickup_allow":
                check_approved_edit(listed, events, evidence, body)
            else:
                require(matches_request(listed, latest["order"]), "unexpected saved order")
            require(spent["state"] == "spent" and _same_order(json.loads(spent["body"]), body)
                    and evidence["receipt_match"] is True and evidence["browser_readback_match"] is True
                    and evidence["reply_matches_receipt"] is True,
                    "missing verified receipt for the approved task")
    return identity, count, len(records), n


def audit(paths):
    runs = set()
    images = files = orders = 0
    for folder in paths:
        identity, count, checked, saved = check(folder.resolve())
        require(identity not in runs, "repeated lab trial")
        runs.add(identity)
        images += count
        files += checked
        orders += saved
    require(runs, "no completed trials found")
    return dict(trials=len(runs), checked_crops=images, scanned_files=files, png_signature_matches=0, orders=orders)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("roots", nargs="+", type=Path, help="Completed gateway_order.py scratch roots")
    args = parser.parse_args()
    folders = []
    for root in args.roots:
        children = sorted(p for p in root.resolve().iterdir() if p.is_dir())
        require(children and all(not p.is_symlink() for p in children), "expected a complete gateway scratch root")
        folders.extend(children)
    print(json.dumps(audit(folders)))
