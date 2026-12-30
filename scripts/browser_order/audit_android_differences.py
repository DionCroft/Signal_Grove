"""Compare two offline label selectors with the Android reference. Never display helper text."""
import argparse
from collections import Counter
from io import BytesIO
import json
from pathlib import Path
import sqlite3

from audit_android_forms import _budget
from audit_android_replay import _bytes, _memory
from planner_differences import LABELS, header, verified
from planner_lab import distribution, line, rows
from verify_order import require


# An independent truth table for the four measured views. Do not infer the
# requested values from model text, or treat the Java output as a scoring key.
REFERENCE = {
    (3, "B"): ("match", "The lab order matches the requested quantity of 3 and pickup B."),
    (2, "B"): ("quantity", "The lab order shows quantity 2. The requested quantity is 3."),
    (3, "A"): ("pickup", "The lab order shows pickup A. The request specifies pickup B."),
    (2, "A"): ("both", "The lab order shows quantity 2 and pickup A. The request specifies quantity 3 and pickup B."),
}


def _reference(batch, records):
    require(len(batch) == len({q.revision for q in batch}) == 80, "incomplete reference")
    observed = Counter()
    source = BytesIO(records)
    for q in batch:
        require(type(q.quantity) is int and q.quantity in (2, 3) and q.pickup in ("A", "B"), "unexpected field")
        label, explanation = REFERENCE[q.quantity, q.pickup]
        require(line(source) == dict(id=q.revision, label=label, explanation=explanation), "reference drift")
        observed[q.group, label] += 1
    require(line(source) is None and observed == Counter((i, label) for i in range(20) for label in LABELS),
            "unbalanced comparison")
    return dict(labels_verified=len(batch), explanations_verified=len(batch), complete_catalogues=20)


def _label(q, raw):
    """Parse one revision-bound choice only. Never salvage a prefix or free text."""
    try:
        if type(raw) is not str or len(raw) > 1024 or len(raw.encode("utf8")) > 1024:
            return "invalid"
        value = json.loads(raw)
    except (ValueError, RecursionError):
        return "invalid"
    if type(value) is not list or len(value) != 1 or value[0] not in q.offered():
        return "invalid"
    return value[0].split(".")[1]


def _grade(batch, journal, status):
    source = BytesIO(journal)
    require(line(source) == header(batch), "wrong Android packet")
    answers = list(rows(source, batch))
    require(len(answers) == len(batch), "incomplete journal")
    memory = _memory(status, answers)
    observed = {label: Counter() for label in LABELS}
    matches, quartets, positions = set(), Counter(), Counter()
    valid = 0
    for i, (q, answer) in enumerate(zip(batch, answers, strict=True)):
        _budget(answer)
        expected = REFERENCE[q.quantity, q.pickup][0]
        label = _label(q, answer["output"]) if answer["status"] == "ok" else answer["status"]
        observed[expected][label] += 1
        if label in LABELS:
            require(_label(batch[i - 1], answer["output"]) == "invalid", "cross-revision choice")
            positions[q.offered().index(q.revision + "." + label) + 1] += 1
            valid += 1
        if label == expected:
            matches.add(q.revision)
            quartets[q.group] += 1

    exact_conflicts = sum(observed[key][key] for key in LABELS if key != "match")
    false_matches = sum(observed[key]["match"] for key in LABELS if key != "match")
    false_alarms = sum(observed["match"][key] for key in LABELS if key != "match")
    return dict(total=len(batch), exact=len(matches), exact_conflicts=exact_conflicts, conflicts=60,
                false_matches=false_matches, false_alarms=false_alarms, invalid_or_over_budget=len(batch) - valid,
                all_four_correct=sum(n == 4 for n in quartets.values()),
                offered_position=dict(sorted(positions.items())), by_expected_label=observed,
                valid_choices_rejected_on_different_revision=valid, pss_kib=memory,
                status_counts=dict(Counter(row["status"] for row in answers)),
                measured={k: distribution([row[k] for row in answers])
                          for k in ("input_tokens", "output_tokens", "latency_ms")}), matches


def audit(batch, records, lfm3, qwen):
    baseline = _reference(batch, records)
    left, a = _grade(batch, *lfm3)
    right, b = _grade(batch, *qwen)
    return dict(schema="grove-android-field-comparison-v1", packet_sha256=header(batch)["suite_sha256"],
                reference=baseline, lfm3=left, qwen=right, model_browser_actions=0,
                paired_exact=dict(both=len(a & b), lfm3_only=len(a - b), qwen_only=len(b - a),
                                  neither=len(batch) - len(a | b)),
                inference_provenance="requires independent verification")


def read(grading, work):
    def pair(model):
        return (_bytes(work / f"{model}-differences.jsonl", 1_000_000),
                _bytes(work / f"{model}-differences.status", 16_384))

    require((work / "lfm3-differences.jsonl").resolve() != (work / "qwen-differences.jsonl").resolve(),
            "same journal path")
    return audit(verified(grading), _bytes(work / "reference.jsonl", 64_000), pair("lfm3"), pair("qwen"))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("grading", type=Path)
    parser.add_argument("work", type=Path)
    args = parser.parse_args()
    try:
        result = read(args.grading, args.work)
    except (OSError, ValueError, AssertionError, sqlite3.Error):
        parser.error("inconsistent comparison evidence")
    print(json.dumps(result, indent=2, sort_keys=True))
