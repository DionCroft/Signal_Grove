"""Construct private Android form trials only after the disposable browser has closed."""
import argparse
from contextlib import closing
from dataclasses import replace
from hashlib import sha256
import json
from pathlib import Path
from secrets import token_hex
import sqlite3

from order_site import catalogue
from planner_checklist import FORM
from planner_lab import read_nonce
from planner_pages import read_catalogue, render_catalogue
from planner_reference import propose
from planner_suite import LIMITS, compact, export_bytes, holdout, probes, tag
from verify_order import require


SCHEMA = "grove-form-holdout-v1"
PRIMARY = ("quantity", "pickup", "complete_form")
CONFLICTS = ("pickup_conflict", "quantity_conflict")
CONTROL = """Check the filled form for three blue notebooks and Pickup B. The selected SKU is already correct.
If current.quantity is 3 AND current.pickup is "B", use op "request_review" and the request_review ID as element.
If either value differs, use op "stop" and omit element. Never overwrite or submit a conflicting form.
Return only one JSON object. Include op and the exact revision from the page. Include element only for request_review."""


def groups(nonce):
    """Use each of 20 fresh catalogues for three original questions and a paired conflict test."""
    seeds = holdout(nonce)
    require(len(set(seeds)) == len(seeds) == LIMITS["comparison_seeds"] == 20, "wrong catalogue count")
    quantity = set(sorted(seeds, key=lambda seed: tag(SCHEMA, seed))[:10])
    for seed in seeds:
        selected = CONFLICTS[int(seed in quantity)]
        by_case = {p.case: p for p in probes(seed, form_checks=True)}
        questions, states = [], []
        for case in (*PRIMARY, "review_control", selected):
            probe = by_case[case]
            view = probe.prompt.rsplit("\n", 1)[-1]
            question = replace(probe, prompt=(FORM if case in PRIMARY else CONTROL) + "\n" + view)
            require(propose(question.prompt) == question.expected, "wrong independent form key")
            states.append(json.loads(view)["current"])
            questions.append(question)
        items, fields = read_catalogue(render_catalogue(seed))
        yield seed, dict(items=items, fields=fields, states=states), questions


def shuffled(questions):
    require(len(questions) == len({p.revision for p in questions}) == 100, "missing or repeated observation")
    return sorted(questions, key=lambda p: tag(SCHEMA, "shuffle", p.revision))


def header(questions):
    return dict(schema=SCHEMA, scope="unseen_forms", suite_sha256=sha256(export_bytes(questions)).hexdigest())


def _check_db(folder, seed):
    path = folder / "orders.sqlite"
    require(path.is_file() and not path.is_symlink(), "missing site ledger")
    with closing(sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True)) as db:
        require(db.execute("SELECT seed FROM run").fetchall() == [(seed,)], "wrong catalogue ledger")
        db.row_factory = sqlite3.Row
        require([dict(row) for row in db.execute("SELECT * FROM items ORDER BY rowid")] == catalogue(seed),
                "unexpected stored items")
        for table in ("review", "submissions", "orders"):
            require(db.execute(f"SELECT count(*) FROM {table}").fetchone()[0] == 0, "unexpected site effect")


def capture_all(browser, root, nonce):
    """Write the measured DOM data to the private grading directory, never to a model workspace."""
    from form_witness import capture

    capture_groups(browser, root, nonce, groups, capture)


def capture_groups(browser, root, nonce, build_groups, capture):
    root.mkdir()
    with (root / "batch.txt").open("xb") as output:
        output.write((nonce + "\n").encode("ascii"))
    for i, (seed, expected, _) in enumerate(build_groups(nonce)):
        folder = root / str(i)
        folder.mkdir()
        actual = capture(browser, seed, folder, [state.copy() for state in expected["states"]])
        require(compact(actual) == compact(expected), "form differs from measured controls")
        _check_db(folder, seed)
        with (folder / "observed.json").open("xb") as output:
            output.write((compact(actual) + "\n").encode("ascii"))


def verified_groups(root):
    """Require all five measured states and a closed zero-effect ledger for each catalogue."""
    return verify_groups(root, groups)


def verify_groups(root, build_groups):
    result = []
    for i, (seed, expected, questions) in enumerate(build_groups(read_nonce(root / "batch.txt"))):
        folder = root / str(i)
        require(folder.is_dir() and not folder.is_symlink(), "missing form observation")
        require((folder / "observed.json").read_bytes() == (compact(expected) + "\n").encode("ascii"),
                "stored observation drift")
        _check_db(folder, seed)
        result.append(questions)
    return result


def export(root, packet):
    questions = shuffled([p for group in verified_groups(root) for p in group])
    with packet.open("xb") as output:
        output.write(export_bytes(questions))
    return header(questions)


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("grading", type=Path)
    cli.add_argument("packet", type=Path)
    cli.add_argument("--capture", action="store_true", help="Collect a new private batch before export")
    cli.add_argument("--batch", type=Path, help="Use a separately retained private batch for capture")
    args = cli.parse_args()
    if args.batch and not args.capture:
        cli.error("--batch requires --capture")
    if args.packet.exists() or args.grading.resolve() in args.packet.resolve().parents:
        cli.error("use a new packet outside the grading directory")
    if args.capture:
        from playwright.sync_api import sync_playwright
        nonce = read_nonce(args.batch) if args.batch else token_hex(32)
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(headless=True, args=["--disable-background-networking"])
            try:
                capture_all(browser, args.grading, nonce)
                print("Chromium", browser.version)
            finally:
                browser.close()
    print(compact(export(args.grading, args.packet)))
