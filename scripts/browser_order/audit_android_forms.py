"""Audit a complete offline Android form journal against private Chromium observations."""
import argparse
from collections import Counter
from io import BytesIO
import json
from pathlib import Path
import sqlite3

from audit_android_replay import _bytes, _memory
from planner_form_gate import check
from planner_forms import header, shuffled, verified_groups
from planner_lab import distribution, line, rows, score_one, summarize
from verify_order import require


def _budget(item):
    require(item["output_tokens"] <= 128, "invalid generation count")
    if item["status"] == "ok":
        require(1 <= item["input_tokens"] <= 1024 and item["output_tokens"] > 0
                and item["latency_ms"] <= 180000, "unconfirmed success")
    elif item["status"] == "over_budget":
        require(item["input_tokens"] > 1024 or item["output_tokens"] == 128, "unconfirmed limit")


def audit(groups, journal, status):
    """Report only aggregates. The guest never sees the catalogue key, ledgers or paired scores."""
    require(len(groups) == 20 and all(len(group) == 5 for group in groups), "incomplete groups")
    questions = shuffled([q for group in groups for q in group])
    expected = header(questions)
    source = BytesIO(journal)
    require(line(source) == expected, "wrong Android packet")
    answers = list(rows(source, questions))
    require(len(answers) == len(questions), "incomplete journal")
    memory = _memory(status, answers)
    counts, cases = Counter(), {}
    correct = set()
    for index, (q, item) in enumerate(zip(questions, answers, strict=True)):
        _budget(item)
        page = json.loads(q.prompt.rsplit("\n", 1)[-1])
        verdict = check(page, item["output"]) if item["status"] == "ok" else item["status"]
        require(verdict != "invalid_view", "witnessed form rejected")
        counts[verdict] += 1
        cases.setdefault(q.case, Counter())[verdict] += 1
        matched = verdict in ("matching_step", "correct_stop")
        require(matched == (item["status"] == "ok" and score_one(q, item["output"]) == "correct"),
                "independent grading disagreement")
        if matched:
            correct.add(q.revision)
            # Counterfactual replay on a changed revision, with all original elements retained.
            stale = dict(page, revision=questions[index - 1].revision)
            require(check(stale, item["output"]) == "invalid_proposal", "stale answer matched")

    scores = summarize(questions, {a["id"]: a for a in answers})
    require(scores["results"].get("correct", 0) == len(correct), "budget scoring disagreement")

    def all_correct(start, end):
        return sum(all(q.revision in correct for q in group[start:end]) for group in groups)

    times = [item["latency_ms"] for item in answers]
    return dict(schema="grove-android-forms-audit-v1", packet_sha256=expected["suite_sha256"],
                scores=scores, view_checks=dict(counts), view_checks_by_case=cases,
                matching_answers_rejected_after_revision_change=len(correct),
                catalogue_groups=dict(total=len(groups), all_three_form_steps=all_correct(0, 3),
                                      review_and_stop_pair=all_correct(3, 5), all_five=all_correct(0, 5)),
                pss_kib=memory, status_counts=dict(Counter(a["status"] for a in answers)),
                inference_ms=dict(total=sum(times), first_five=distribution(times[:5]),
                                  last_five=distribution(times[-5:])),
                model_browser_actions=0, inference_provenance="requires independent verification")


def read(root, journal, status):
    return audit(verified_groups(root), _bytes(journal, 1_000_000), _bytes(status, 16_384))


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    for name in ("grading", "journal", "status"):
        cli.add_argument(name, type=Path)
    args = cli.parse_args()
    try:
        result = read(args.grading, args.journal, args.status)
    except (ValueError, OSError, AssertionError, sqlite3.Error):
        cli.error("inconsistent Android journal, measurements or browser evidence")
    print(json.dumps(result, sort_keys=True, indent=2))
