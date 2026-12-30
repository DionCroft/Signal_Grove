"""Read completed gateway trials and report only aggregate, synthetic evidence."""
import argparse
from contextlib import closing
import json
from pathlib import Path
import sqlite3

from verify_order import matches_request, require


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
    require([e["sequence"] for e in events] == list(range(1, evidence["browser_activity_events"] + 1)),
            "missing or repeated observation")
    reviews = [e for e in events if e["kind"] == "review"]
    require(reviews and len(reviews) == evidence["review_count"], "missing review")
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
                                "phone_ack_lost_after_commit", "correct_pickup", "pause_resume",
                                "stop_during_save", "delayed_pickup", "stalled_controller", "unchanged_step"):
            expected = "verified"
        elif evidence["case"] in ("deny", "correct_pickup_deny", "preview_withheld", "early_pickup_allow",
                                  "expired", "wrong_profile", "changed_review", "revoked", "stale_revision"):
            expected = "denied"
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
            require(spent["state"] == "spent" and json.loads(spent["body"]) == body
                    and matches_request(listed, latest["order"]) and evidence["receipt_match"]
                    and evidence["browser_readback_match"] and evidence["reply_matches_receipt"],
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
