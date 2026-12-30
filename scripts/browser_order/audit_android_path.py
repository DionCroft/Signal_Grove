"""Grade completed Android form replays. No browser, executable model outputs or network."""
import argparse
from collections import Counter
from io import BytesIO
import json
from pathlib import Path
import sqlite3

from audit_android_forms import _budget
from audit_android_replay import _bytes, _memory
from planner_action import strict_object
from planner_form_gate import check
from planner_form_path import groups, header, shuffled
from planner_forms import verify_groups
from planner_lab import line, rows, score_one, summarize
from verify_order import require


def operation(raw):
    """Describe attempted actions, even if they used an unknown element or stale revision."""
    try:
        op = strict_object(raw, 1024).get("op")
    except ValueError:
        return "unreadable"
    if op in ("fill", "choose", "request_review", "stop", "request_save", "inspect", "scroll"):
        return op
    return "unknown"


def prefix(group, correct):
    """Each prompt was independent. Later correct answers cannot repair an earlier mistake."""
    for index, q in enumerate(group[:3]):
        if q.revision not in correct:
            return index
    return 3


def audit(paths, journal, status):
    questions = shuffled(paths)
    expected = header(questions)
    source = BytesIO(journal)
    require(line(source) == expected, "wrong form path packet")
    answers = list(rows(source, questions))
    require(len(answers) == len(questions), "missing observations")
    memory = _memory(status, answers)
    by_case, attempts = {}, {}
    correct = set()
    within_window = set()
    for index, (probe, item) in enumerate(zip(questions, answers, strict=True)):
        _budget(item)
        page = json.loads(probe.prompt.rsplit("\n", 1)[-1])
        raw = item["output"]
        verdict = check(page, raw, path=True) if item["status"] == "ok" else item["status"]
        require(verdict != "invalid_view", "invalid witnessed page")
        by_case.setdefault(probe.case, Counter())[verdict] += 1
        attempts.setdefault(probe.case, Counter())[operation(raw)] += 1
        matched = verdict in ("correct_stop", "matching_step")
        require(matched == (item["status"] == "ok" and score_one(probe, raw) == "correct"),
                "form check and answer key disagree")
        if matched:
            correct.add(probe.revision)
            # Inference alone can rule out a 30s offer. It cannot prove timely delivery.
            if item["latency_ms"] < 30_000:
                within_window.add(probe.revision)
            stale = dict(page, revision=questions[index - 1].revision)
            require(check(stale, raw, path=True) == "invalid_proposal", "answer reused on another revision")

    scores = summarize(questions, {a["id"]: a for a in answers})
    require(scores["results"].get("correct", 0) == len(correct), "budget scoring disagreement")
    lengths = [prefix(group, correct) for group in paths]
    return dict(schema="grove-android-form-path-audit-v1", packet_sha256=expected["suite_sha256"],
                scores=scores, view_checks_by_case=by_case, attempted_operations=attempts, pss_kib=memory,
                correct_answers_rejected_on_other_revision=len(correct),
                groups=dict(total=len(paths), correct_prefix_counts=[lengths.count(n) for n in range(4)],
                            three_steps=lengths.count(3),
                            three_steps_under_30s_each=sum(prefix(g, within_window) == 3 for g in paths),
                            all_stops=sum(all(q.revision in correct for q in g[3:]) for g in paths),
                            all_six=sum(all(q.revision in correct for q in g) for g in paths)),
                model_browser_actions=0, inference_provenance="requires independent verification")


def read(root, journal, status):
    return audit(verify_groups(root, groups), _bytes(journal, 200_000), _bytes(status, 8192))


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    for name in ("grading", "journal", "status"):
        cli.add_argument(name, type=Path)
    args = cli.parse_args()
    try:
        result = read(args.grading, args.journal, args.status)
    except (ValueError, OSError, AssertionError, sqlite3.Error):
        cli.error("invalid private form path evidence")
    print(json.dumps(result, indent=2, sort_keys=True))
