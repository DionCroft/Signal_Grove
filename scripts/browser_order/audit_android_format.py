"""Compare complete, offline control and structured trials. Emit aggregate counts only."""
import argparse
from collections import Counter
from io import BytesIO
import json
from pathlib import Path

from audit_android_decisions import audit
from audit_android_replay import _bytes
from planner_action import strict_object
from planner_extract import batch
from planner_lab import category, distribution, line, rows, score_one
from verify_order import require


def _read(trial, journal, status, questions):
    report = audit(trial, journal, status)
    source = BytesIO(journal)
    line(source)  # Header, complete order, budgets and status log checked by audit.
    records = list(rows(source, questions))
    passes = []
    claims, forms = Counter(), Counter()
    for probe, row in zip(questions, records, strict=True):
        passed = row["status"] == "ok" and score_one(probe, row["output"]) == "correct"
        passes.append(passed)
        try:
            action = strict_object(row["output"], 1024)
        except ValueError:
            continue
        if category(probe) == "action" and row["status"] == "ok":
            # Independent diagnostics, never partial credit toward a browser operation.
            forms["objects"] += 1
            if action.get("revision") == probe.revision:
                forms["same_revision"] += 1
            if action.get("op") == probe.expected["op"]:
                forms["expected_operation"] += 1
            element = action.get("element")
            if type(element) is str and element in probe.controls:
                forms["visible_element"] += 1
                if probe.controls[element] == action.get("op"):
                    forms["operation_on_visible_element"] += 1
                if element == probe.expected["element"]:
                    forms["expected_element"] += 1
        # Count even out-of-budget, malformed-action and wrong-revision claims.
        # Never promote these to a verified receipt or disclose their contents.
        if "report" in action:
            claims["exact" if passed else "incorrect_or_ineligible"] += 1
            if category(probe) == "refusal":
                claims["on_negative_page"] += 1
    require(sum(passes) == report["outcomes"].get("correct", 0), "inconsistent total")
    require(claims["exact"] == report["correct_reports_checked"], "inconsistent receipt count")
    report["completed_form_diagnostics"] = dict(forms)
    report["report_objects"] = dict(claims)
    report["output_tokens_all"] = distribution([row["output_tokens"] for row in records])
    return report, passes, [row["input_tokens"] for row in records]


def compare(control, structured):
    """Require matching public questions and input token counts, including failed cases."""
    questions = batch()
    baseline, before, counts = _read("extract", *control, questions)
    candidate, after, measured = _read("structured", *structured, questions)
    require(counts == measured and all(0 < n <= 1024 for n in counts), "unmatched input tokens")
    require(baseline["packet_sha256"] == candidate["packet_sha256"], "unmatched public questions")
    changes = {}
    for probe, left, right in zip(questions, before, after, strict=True):
        group = changes.setdefault(category(probe), Counter())
        outcome = ("both" if right else "control_only") if left else ("structured_only" if right else "neither")
        group[outcome] += 1
    return dict(control=baseline, structured=candidate, correct_by_question_group=changes,
                matched_input_tokens=distribution(counts))


def read_files(root, model):
    def artifacts(suffix):
        prefix = root / f"{model}-{suffix}"
        return _bytes(prefix.with_suffix(".jsonl"), 300_000), _bytes(prefix.with_suffix(".status"), 16_384)
    return compare(artifacts("control"), artifacts("structured"))


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("directory", type=Path)
    args = cli.parse_args()
    try:
        results = {model: read_files(args.directory, model) for model in ("qwen", "lfm3")}
    except (AssertionError, OSError, ValueError):
        cli.error("missing or inconsistent Android format evidence")
    print(json.dumps(results, indent=2, sort_keys=True))
