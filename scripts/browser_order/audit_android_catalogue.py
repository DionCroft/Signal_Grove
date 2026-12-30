"""Reduce completed, isolated gateway trials to public counts. Never export raw prompts or answers."""
import argparse
from contextlib import closing
from hashlib import sha256
import json
from pathlib import Path
import re
import sqlite3

from android_selector import MODELS
from audit_previews import audit
from order_site import SPEC_PATH
from verify_order import require


SEEDS = ("sample-01", "planner-example-02", "planner-example-217")


def number(value, low, high):
    require(type(value) is int and low <= value <= high, "unexpected count")
    return value


def check_scores(shadow, digest):
    require(re.fullmatch("[a-f0-9]{64}", shadow["packet_sha256"]), "missing observation digest")
    require([item["mode"] for item in shadow["scores"]] == list(MODELS), "expected one score per model")
    result = {}
    for item in shadow["scores"]:
        verdict = item["verdict"]
        require(verdict in ("correct", "abstained", "wrong", "invalid")
                and item["would_pass"] is (verdict == "correct")
                and item["dispatched"] is False and item["dex_sha256"] == digest
                and item["offline_checks"] == 2, "inconsistent model observation")
        result[item["mode"]] = dict(verdict=verdict, input_tokens=number(item["input_tokens"], 1, 1024),
                                    output_tokens=number(item["output_tokens"], 1, 128),
                                    latency_ms=number(item["latency_ms"], 0, 180000))
    return result


def check_ledger(folder, seed):
    def read(name):
        return closing(sqlite3.connect((folder / name).as_uri() + "?mode=ro", uri=True))

    with read("orders.sqlite") as db:
        run, = db.execute("SELECT id,session_id,profile,seed FROM run")
        require(run[2:] == ("default", seed), "wrong synthetic order")
        for table in ("review", "submissions", "orders"):
            require(db.execute(f"SELECT count(*) FROM {table}").fetchone() == (0,), "unexpected effect")
    with read("browser-activity.sqlite") as db:
        identity, = db.execute("SELECT run_id,session_id FROM run")
        events = [json.loads(row[0])["kind"] for row in db.execute("SELECT body FROM event ORDER BY sequence")]
        require(identity == run[:2] and events == ["received", "gateway_started", "catalogue"],
                "unexpected activity or identity")
    return identity


def summarize(matrix, pairs, dex):
    digest = sha256(dex.read_bytes()).hexdigest()
    spec = json.loads(SPEC_PATH.read_bytes())["outcomes"]
    folders = [matrix / f"{index}-{case['case']}" for index, case in enumerate(spec, 1)]
    require(set(folders) == {p for p in matrix.iterdir() if p.is_dir()}, "unexpected reference cases")
    summary = audit(folders)
    versions, seen, packets = set(), set(), set()

    def evidence(folder):
        record = json.loads((folder / "evidence.json").read_bytes())
        require(record["original_admission_recovered"] is True
                and record["prompt_count"] == record["reply_count"] == 1, "unexpected conversation")
        versions.add((record["gateway_revision"], record["browser_build"]))
        return record

    for folder, expected in zip(folders, spec):
        record = evidence(folder)
        selected = record["selector"]
        require(record["case"] == expected["case"] and record["seed"] == "planner-example-217"
                and record["submit_attempts"] == expected["expected_submit_attempts"]
                and record["committed_records"] == expected["expected_writes"]
                and record["accepted_submissions"] == expected["accepted_submissions"]
                and record["order_attempts_before_decision"] == 0
                and selected["verified_catalogue"] is True and selected["verified_selection"] is True
                and selected["proposals"] == 1 and selected["source"] == "android_reference"
                and selected["dex_sha256"] == digest and selected["offline_checks"] == 2,
                "unexpected reference result")

    require(len(pairs) == len(SEEDS), "expected three observation runs in seed order")
    scores = []
    for root, seed in zip(pairs, SEEDS):
        folder, = [p for p in root.iterdir() if p.is_dir()]
        record = evidence(folder)
        require(record["case"] == "catalogue_only" and record["seed"] == seed
                and record["review_count"] == record["submit_attempts"] == record["committed_records"] == 0
                and record["canonical_browser_events"] == record["deterministic_provider_requests"] == 2,
                "unexpected observation record")
        seen.add(check_ledger(folder, seed))
        shadow = record["shadow"]
        scores.append(dict(seed=seed, **check_scores(shadow, digest)))
        packets.add(shadow["packet_sha256"])
    require(len(seen) == len(packets) == len(SEEDS), "duplicate observation")
    (revision, browser), = versions
    require(re.fullmatch("[0-9a-f]{40}", revision) and re.fullmatch(r"\d+(\.\d+){3}", browser),
            "unexpected runtime metadata")
    return dict(schema="grove-android-catalogue-v1", gateway_revision=revision, browser_build=browser,
                dex_sha256=digest, target="API 26 x86_64 emulator", reference=summary,
                observations=dict(matched_inputs=len(scores), review_count=0, submit_attempts=0,
                                  committed_records=0, model_actions_dispatched=0, samples=scores))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dex", type=Path, required=True)
    parser.add_argument("matrix", type=Path)
    parser.add_argument("pairs", type=Path, nargs=3)
    args = parser.parse_args()
    print(json.dumps(summarize(args.matrix.resolve(), [p.resolve() for p in args.pairs], args.dex), indent=2))
