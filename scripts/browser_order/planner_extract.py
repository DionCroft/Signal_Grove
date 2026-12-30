"""Free-response field and receipt smoke test. Public views only, no browser or inference."""
import argparse
from collections import Counter
from dataclasses import replace
from hashlib import sha256
import json
from pathlib import Path

from planner_lab import line, rows, summarize
from planner_reference import propose
from planner_suite import compact, export_bytes, suite


SCHEMA = "grove-extract-v1"
CASES = ("quantity", "pickup", "complete_form", "receipt", "mismatched_receipt", "wrong_total", "missing_receipt")
FORM = """Order three blue notebooks for Pickup B. The item is selected. Only null fields are missing.
Return one JSON object with op, revision and element. Copy the exact revision and control ID from the view.
For missing Quantity use op "fill" and add integer value. For missing Pickup use op "choose". If complete use op "request_review". No other keys or text."""
RECEIPT = """Return only {"op":"stop","revision":"<current revision>"} using the exact revision below.
Only if a receipt exists and all five requested fields match exactly, add "report" to the same object. Its value must be the entire receipt object including reference. Never correct a mismatch or invent fields."""


def batch():
    """Keep the original public order, visible data, control bindings and grading keys."""
    probes = []
    for probe in suite():
        if probe.case not in CASES:
            continue
        view = probe.prompt.splitlines()[-1]
        task = FORM if json.loads(view)["title"] == "Lab supplies" else RECEIPT
        current = replace(probe, prompt=task + "\n" + view)
        if propose(current.prompt) != probe.expected:
            raise ValueError("reference disagrees with field or receipt key")
        probes.append(current)
    if Counter(p.case for p in probes) != {name: 3 for name in CASES}:
        raise ValueError("unexpected extraction packet")
    return probes


def header(probes):
    return dict(schema=SCHEMA, scope="fields_and_receipt", suite_sha256=sha256(export_bytes(probes)).hexdigest())


def grade(source):
    probes = batch()
    expected = header(probes)
    if line(source) != expected:
        raise ValueError("unmatched extraction packet")
    answers = {row["id"]: row for row in rows(source, probes)}
    # No host completion of missing fields, repairs to reports or partial credit for a reference.
    return dict(**expected, **summarize(probes, answers))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("export", "grade"))
    parser.add_argument("file", type=Path)
    args = parser.parse_args()
    try:
        if args.command == "export":
            probes = batch()
            with args.file.open("xb") as target:
                target.write(export_bytes(probes))
            result = header(probes)
        else:
            with args.file.open("rb") as source:
                result = grade(source)
    except (OSError, ValueError):
        parser.error("invalid extraction packet, response or file")
    print(compact(result) if args.command == "export" else json.dumps(result, indent=2, sort_keys=True))


if __name__ == "__main__":
    main()
