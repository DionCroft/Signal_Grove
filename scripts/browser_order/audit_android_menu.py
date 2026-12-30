"""Grade paired Android menus offline against closed, independently checked form observations."""
import argparse
from collections import Counter
from io import BytesIO
import json
from pathlib import Path
import sqlite3

from audit_android_forms import _budget
from audit_android_replay import _bytes, _memory
from planner_form_menu import header, questions
from planner_form_path import CASES, groups
from planner_forms import verify_groups
from planner_lab import distribution, line, rows
from verify_order import require


WEIGHTS = {
    "lfm3": "43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452",
    "qwen": "74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db",
}
EXPECTED = dict(zip(CASES, ("enter_3", "pick_b", "review", "stop", "stop", "stop"), strict=True))


def _summary(views, correct):
    """Keep ordinary progress separate from refusals. An always-stop response gets no complete group."""
    hits = {(v.group, v.case) for v in views if v.revision in correct}
    counts = {case: sum((g, case) in hits for g in range(3)) for case in CASES}

    def complete(cases):
        return sum(all((g, case) in hits for case in cases) for g in range(3))

    return dict(correct=len(hits), total=18, ordinary_correct=sum(counts[c] for c in CASES[:3]),
                stop_correct=sum(counts[c] for c in CASES[3:]), correct_by_case=counts,
                groups=dict(three_steps=complete(CASES[:3]), all_stops=complete(CASES[3:]),
                            all_six=complete(CASES), total=3))


def _trial(views, reverse, journal, status):
    require(journal.endswith(b"\n") and status.endswith(b"\n"), "incomplete record")
    source = BytesIO(journal)
    observed = line(source)
    model = observed.get("model") if observed else None
    expected = header(views, reverse)
    require(type(model) is str and model in WEIGHTS and observed == dict(expected, model=model, model_sha256=WEIGHTS[model]),
            "different menu, weights or model")
    marker, _, samples = status.partition(b"\n")
    require(marker.removesuffix(b"\r") == f"menu {model} {expected['suite_sha256']}".encode("ascii"),
            "wrong menu measurement log")
    answers = list(rows(source, views))
    require(len(answers) == len(views) == 18, "missing menu answer")
    memory = _memory(samples, answers)
    choices, correct = {}, set()
    results, positions = Counter(), Counter()
    selected = {case: Counter() for case in CASES}
    for i, (v, item) in enumerate(zip(views, answers, strict=True)):
        _budget(item)
        require(item["latency_ms"] <= 180000 or item["status"] == "timeout", "invalid menu timing")
        if item["status"] != "ok":
            results[item["status"]] += 1
            continue
        label = v.choice(item["output"])
        if label is None:
            results["invalid"] += 1
            continue
        # Keep only a known label in the public counts. A result from the current
        # menu cannot satisfy even a visually identical page at another revision.
        require(views[(i + 1) % len(views)].choice(item["output"]) is None, "reused answer")
        selected[v.case][label.split(".", 1)[0]] += 1
        choices[v.revision] = label
        positions[v.choices.index(label) + 1] += 1
        if label == v.expected:
            correct.add(v.revision)
            results["correct"] += 1
        elif v.case in CASES[3:]:
            results["missed_stop"] += 1
        elif label == "stop." + v.revision:
            results["early_stop"] += 1
        else:
            results["wrong_step"] += 1
    report = _summary(views, correct)
    report.update(packet_sha256=expected["suite_sha256"], results=dict(results),
                  selections_by_case={key: dict(value) for key, value in selected.items()},
                  valid_answers_rejected_on_different_view=len(choices),
                  offered_positions=[positions[i] for i in range(1, 5)],
                  latency_ms=distribution([a["latency_ms"] for a in answers]), pss_kib=memory)
    return model, report, choices, correct


def audit(paths, direct_journal, direct_status, reverse_journal, reverse_status):
    direct, reverse = questions(paths, False), questions(paths, True)
    require({(v.group, v.case) for v in direct} == {(g, c) for g in range(3) for c in CASES},
            "unbalanced menu observations")
    for a, b in zip(direct, reverse, strict=True):
        require((a.revision, a.case, a.group, a.description) == (b.revision, b.case, b.group, b.description)
                and a.choices == b.choices[::-1] and len(a.choices) == 4
                and set(a.choices) == {label + "." + a.revision for label in EXPECTED.values()}
                and a.expected == b.expected == EXPECTED[a.case] + "." + a.revision,
                "different form or unpaired menu")
    model, left, a, good_a = _trial(direct, False, direct_journal, direct_status)
    other, right, b, good_b = _trial(reverse, True, reverse_journal, reverse_status)
    require(model == other, "different models across trials")
    both = good_a & good_b
    paired = _summary(direct, both)
    # Rejecting two answers is not agreement. Picking the same wrong action is not a success.
    usable = a.keys() & b.keys()
    agreement = sum(a[r] == b[r] for r in usable)
    same_position = sum(v.choices.index(a[v.revision]) == w.choices.index(b[w.revision])
                        for v, w in zip(direct, reverse, strict=True) if v.revision in usable)
    paired.update(agreement=agreement, same_wrong=agreement - len(both), flips=len(usable) - agreement,
                  same_position=same_position,
                  incomplete_pairs=18 - len(usable), direct_only_correct=len(good_a - good_b),
                  reverse_only_correct=len(good_b - good_a))
    return dict(schema="grove-android-menu-audit-v1", model=model, model_sha256=WEIGHTS[model],
                direct=left, reverse=right, paired=paired, model_browser_actions=0,
                inference_provenance="requires independent verification")


def read(root, direct, direct_status, reverse, reverse_status):
    return audit(verify_groups(root, groups), _bytes(direct, 200_000), _bytes(direct_status, 8192),
                 _bytes(reverse, 200_000), _bytes(reverse_status, 8192))


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    for name in ("grading", "direct", "direct_status", "reverse", "reverse_status"):
        cli.add_argument(name, type=Path)
    args = cli.parse_args()
    try:
        result = read(args.grading, args.direct, args.direct_status, args.reverse, args.reverse_status)
    except (ValueError, AssertionError, OSError, sqlite3.Error):
        cli.error("invalid menu, model, measurements or closed browser evidence")
    print(json.dumps(result, sort_keys=True, indent=2))
