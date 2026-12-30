"""Reconcile the isolated controller matrix with Hermes' durable browser call records."""
import argparse
from contextlib import closing
from hashlib import sha256
import json
from pathlib import Path
import re
import sqlite3

from audit_previews import check
from guarded_scripts import script
from hermes_driver import browser_scripts
from order_site import SPEC_PATH, catalogue
from planner_action import strict_object
from selector_scripts import observe_script
from verify_order import matches_request, require


SEED = "planner-example-217"
FORM = ("item", "quantity", "pickup", "review")
FAULTS = {"wrong_quantity": 2, "stale_action": 3, "stale_revision": 3, "page_changed": 4}
SPEC = json.loads(SPEC_PATH.read_bytes())


def verify_programs(records, run_id, index, names, *, refresh=None, destination=None):
    """Read as data only. Compare every operation, including Save, to the fixed program."""
    require(len(records) == len(names) and names[0] == "catalogue", "unexpected number of calls")
    programs = {}
    for name, raw in zip(names, records, strict=True):
        calls = json.loads(raw)
        require(type(calls) is list and len(calls) == 1, "expected a single call")
        call = calls[0]
        fn = call["function"]
        require(call["id"] == "call_lab_" + name and fn["name"] == "browser_exec", "unexpected call")
        arguments = strict_object(fn["arguments"], 8192)
        code = arguments["code"]
        require(type(code) is str and arguments == {"code": code, "timeout_s": 25}, "unexpected arguments")
        if name == "catalogue":
            match = re.match(r"new_tab\('(http://127\.0\.0\.1:[0-9]+/lab/[a-f0-9]{32})'\)\n", code)
            require(match and match[1].endswith("/lab/" + run_id), "different disposable destination")
            if destination is not None:
                require(destination == match[1] + "/save", "program and reviewed destination differ")
            programs = dict(browser_scripts(match[1]), catalogue=observe_script(match[1]))
            programs.update({step: script(step, index) for step in FORM})
            if refresh is not None:
                require(refresh in ((3, "A"), (3, "B"), (2, "B")), "unknown replacement")
                programs["refresh_5"] = browser_scripts(match[1], quantity=refresh[0], pickup=refresh[1])["review"]
        require(code == programs[name], "recorded browser program differs")


def read(folder, name):
    path = (folder / name).resolve(strict=True)
    require(path.is_relative_to(folder), "ledger outside run")
    return closing(sqlite3.connect(path.as_uri() + "?mode=ro", uri=True))


def transcript(folder, names, *, refused):
    items = catalogue(SEED)
    index, = [i for i, row in enumerate(items) if matches_request(items, dict(
        sku=row["sku"], quantity=3, pickup="B", currency="GBP",
        total_pence=row["unit_pence"] * 3 + row["shipping_pence"]))]
    with read(folder, "orders.sqlite") as db:
        (run, sid, profile, seed), = db.execute("SELECT id,session_id,profile,seed FROM run")
        require(profile == "default" and seed == SEED, "unexpected profile or seed")
        db.row_factory = sqlite3.Row
        require([dict(r) for r in db.execute("SELECT * FROM items ORDER BY rowid")] == items,
                "catalogue differs from the public input")
        if refused:
            for table in ("review", "submissions", "orders"):
                require(db.execute(f"SELECT 1 FROM {table} LIMIT 1").fetchone() is None, "effect after refusal")
    with read(folder, "hermes-home/state.db") as db:
        rows = db.execute("SELECT session_id, role, tool_calls, tool_name, tool_call_id, content "
                          "FROM messages ORDER BY id").fetchall()
        require(all(row[0] == sid for row in rows), "different Hermes conversation")
        require([r[5] for r in rows if r[1] == "user"] == [SPEC["prompt"]], "different input")
        verify_programs([r[2] for r in rows if r[2]], run, index, names)
        receipts = [(r[3], r[4]) for r in rows if r[1] == "tool"]
        require(receipts == [("browser_exec", "call_lab_" + name) for name in names], "missing tool result")
    return (run, sid), index


def audit(matrix, faults, dex):
    digest = sha256(dex.read_bytes()).hexdigest()
    identities = set()
    checked = calls = saves = scans = 0
    builds = set()
    settings = {row["case"]: row["expected_writes"] for row in SPEC["outcomes"]}
    require(len(settings) == 10, "different order contract")
    for folder in sorted(p for p in matrix.iterdir() if p.is_dir()):
        require(not folder.is_symlink(), "unexpected run link")
        scope, crops, files, saved = check(folder)
        evidence = json.loads((folder / "evidence.json").read_bytes())
        case = evidence["case"]
        require(case in settings and settings.pop(case) == saved and scope not in identities, "unexpected run")
        identities.add(scope)
        names = ["catalogue", *FORM] + (["save", "readback"] if saved else [])
        identity, index = transcript(folder, names, refused=False)
        selector = evidence["selector"]
        require(identity == scope and crops == 1 and evidence["order_attempts_before_decision"] == 0
                and evidence["canonical_browser_events"] == len(names) * 2
                and evidence["deterministic_provider_requests"] == len(names) + 1
                and evidence["android_prompt"] is False and evidence["android_prompt_and_decision"] is False
                and evidence["client_disconnect_simulated"] is (case == "phone_ack_lost_after_commit")
                and evidence["authenticated_review"] is True, "different handoff")
        require(selector["source"] == "android_step_reference" and selector["mode"] == "reference"
                and selector["verified_catalogue"] is True and selector["verified_selection"] is True
                and selector["dex_sha256"] == digest and selector["verified_steps"] == list(FORM)
                and selector["selected_row"] == index and selector["proposals"] == 4
                and selector["offline_checks"] == 8, "different controller")
        checked += 1
        saves += saved
        scans += files
        calls += len(names)
        builds.add((evidence["gateway_revision"], evidence["browser_build"]))
    require(not settings and len(builds) == 1, "missing outcome or mixed builds")
    (gateway, browser), = builds
    require(re.fullmatch("[a-f0-9]{40}", gateway) and re.fullmatch(r"\d+(\.\d+){3}", browser),
            "unexpected build identifiers")
    prefixes = {}
    for name, length in FAULTS.items():
        folder = faults / name / "1-allow_once"
        names = ["catalogue", *FORM][:length]
        identity, _ = transcript(folder, names, refused=True)
        require(identity not in identities, "duplicate fault trial")
        identities.add(identity)
        prefixes[name] = names
    return dict(seed=SEED, gateway_revision=gateway, browser_build=browser, dex_sha256=digest,
                planner="deterministic_android_reference", approval="synthetic_host",
                completed_cases=checked, fixed_browser_calls=calls, orders=saves,
                completed_cases_without_save=checked - saves, preview_files_scanned=scans,
                refusal_call_prefixes=prefixes, refusal_reviews=0, refusal_submissions=0, refusal_orders=0)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("matrix", "faults", "dex"):
        parser.add_argument(name, type=Path)
    args = parser.parse_args()
    print(json.dumps(audit(args.matrix.resolve(), args.faults.resolve(), args.dex), indent=2))
