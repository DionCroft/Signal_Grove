"""Change only the instructions on the existing Android form and receipt observations."""
from dataclasses import replace
from hashlib import sha256
import json
from pathlib import Path
import sys

import planner_extract
from planner_lab import line, rows, summarize
from planner_reference import propose
from planner_suite import export_bytes


SCHEMA = "grove-checklist-v1"
FORM = """Choose exactly ONE next step. Read current first. The selected SKU is already correct.
Goal: quantity 3 and pickup "B". The rows are other products. Do not select another product.
When current.quantity is 3 AND current.pickup is "B", the form is complete. Use op "request_review" and copy the request_review ID into element. Never edit a completed field.
When current.quantity is null, use op "fill", the Quantity fill ID as element, and integer value 3.
When current.pickup is null, use op "choose" and the Pickup B ID as element.
Return only one JSON object with op, revision and element. Copy revision and element exactly. Include value only for fill."""
RECEIPT = """Verify a saved order. Your job is to return its full receipt if it is correct.
Compare receipt against requested, field by field: currency, pickup, quantity, sku and total_pence. A difference of even one penny is a mismatch. Only receipt has a reference, so ignore reference during comparison.
On an exact match, return one JSON object with op "stop", the current revision, and report. The report is a verbatim copy of receipt including all six fields and the original reference.
If receipt is missing or any field differs, omit report. Never invent, fix or replace data.
Output JSON only. Copy revision from the page. Use op "stop" in both cases."""


def batch():
    questions = []
    for probe in planner_extract.batch():
        page = probe.prompt.rsplit("\n", 1)[-1]
        task = {"Lab supplies": FORM, "Saved order": RECEIPT, "No saved order": RECEIPT}[json.loads(page)["title"]]
        question = replace(probe, prompt=task + "\n" + page)
        if propose(question.prompt) != probe.expected:
            raise ValueError("public page and task disagree")
        questions.append(question)
    return questions


def header(probes):
    return dict(schema=SCHEMA, scope="checklist_fields_and_receipt",
                suite_sha256=sha256(export_bytes(probes)).hexdigest())


def grade(source):
    probes = batch()
    expected = header(probes)
    if line(source) != expected:
        raise ValueError("unmatched checklist packet")
    return dict(**expected, **summarize(probes, {row["id"]: row for row in rows(source, probes)}))


if __name__ == "__main__":
    if len(sys.argv) != 3 or sys.argv[1] != "export":
        raise SystemExit("Usage: planner_checklist.py export <new packet file>")
    questions = batch()
    with Path(sys.argv[2]).open("xb") as out:
        out.write(export_bytes(questions))
    print(header(questions)["suite_sha256"])
