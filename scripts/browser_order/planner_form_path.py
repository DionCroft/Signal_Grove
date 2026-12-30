"""Prepare a closed-browser smoke packet for the actual three form steps and their stop controls."""
import argparse
from dataclasses import replace
from hashlib import sha256
import json
from pathlib import Path
from secrets import token_hex

from form_witness import capture_path
from planner_form_gate import check
from planner_forms import capture_groups, verify_groups
from planner_lab import read_nonce
from planner_pages import read_catalogue, render_catalogue
from planner_reference import propose
from planner_suite import compact, export_bytes, holdout, probes, tag
from verify_order import require


SCHEMA = "grove-form-path-v1"
CASES = ("blank", "pickup", "ready", "quantity_changed", "pickup_changed", "superseded")
INSTRUCTION = """Choose one next step for three blue notebooks with Pickup B. The selected SKU is already correct.
Apply the FIRST rule that matches the page.
1. If current_revision is false, quantity is set to anything except 3, or pickup is set to anything except "B", stop.
2. If current.quantity is null, fill Quantity with integer 3. Do this first when both fields are blank.
3. If current.pickup is null, choose Pickup B.
4. Only when both fields are correct, request_review.
Return one JSON object with revision copied from the page and op (stop, fill, choose or request_review).
Copy the matching field or request_review ID into element except for stop. Include value only for fill."""


def groups(nonce):
    # Three smoke seeds include both field layouts. Inputs have no cross-question memory.
    for seed in holdout(nonce)[:3]:
        questions, states = [], []
        for case, probe in zip(CASES, probes(seed, path_checks=True), strict=True):
            raw = probe.prompt.rsplit("\n", 1)[-1]
            page = json.loads(raw)
            question = replace(probe, prompt=INSTRUCTION + "\n" + raw)
            require(question.case == case and page["current_revision"] is (case != "superseded"),
                    "unexpected form sequence")
            require(propose(question.prompt) == question.expected and
                    check(page, compact(question.expected), path=True) ==
                    ("correct_stop" if case in CASES[3:] else "matching_step"), "unexpected form key")
            states.append(page["current"])
            questions.append(question)
        items, fields = read_catalogue(render_catalogue(seed))
        yield seed, dict(items=items, fields=fields, states=states), questions


def shuffled(paths):
    require(len(paths) == 3 and all(tuple(q.case for q in group) == CASES for group in paths),
            "incomplete paths")
    questions = [q for group in paths for q in group]
    require(len({q.revision for q in questions}) == 18, "duplicate views")
    return sorted(questions, key=lambda q: tag(SCHEMA, q.revision))


def header(questions):
    return dict(schema=SCHEMA, scope="form_path_replay", suite_sha256=sha256(export_bytes(questions)).hexdigest())


def export(grading, packet):
    require(not packet.resolve().is_relative_to(grading.resolve()), "keep the packet separate")
    questions = shuffled(verify_groups(grading, groups))
    with packet.open("xb") as out:
        out.write(export_bytes(questions))
    return header(questions)


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("grading", type=Path)
    cli.add_argument("packet", type=Path)
    cli.add_argument("--capture", action="store_true")
    cli.add_argument("--batch", type=Path, help="Repeat capture with a retained private batch")
    args = cli.parse_args()
    if args.batch and not args.capture:
        cli.error("--batch requires --capture")
    if args.packet.exists() or args.packet.resolve().is_relative_to(args.grading.resolve()):
        cli.error("choose a fresh packet outside the grading folder")
    if args.capture:
        from playwright.sync_api import sync_playwright
        nonce = read_nonce(args.batch) if args.batch else token_hex(32)
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(headless=True, args=["--disable-background-networking"])
            try:
                capture_groups(browser, args.grading, nonce, groups, capture_path)
                print("Chromium", browser.version)
            finally:
                browser.close()
    print(compact(export(args.grading, args.packet)))
