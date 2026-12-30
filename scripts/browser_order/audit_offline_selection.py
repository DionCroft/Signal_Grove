"""Recheck public model responses against the selection gate without a browser or network."""
import argparse
from collections import Counter
import json
from pathlib import Path

from planner_action import parse_action
from planner_lab import distribution, line, rows
from planner_selection import resolve
from planner_selection_lab import header, observations, outcome
from planner_suite import tag


def check(source):
    records = observations()
    probes = [p for p, _ in records]
    expected = header(probes)
    if line(source) != expected:
        raise ValueError("different packet")
    answers = list(rows(source, probes))
    if len(answers) != len(records):
        raise ValueError("journal incomplete")
    categories = {"selection": Counter(total=0, correct=0), "refusal": Counter(total=0, correct=0)}
    reasons, metrics = Counter(), {k: [] for k in ("input_tokens", "output_tokens", "latency_ms")}
    accepted = stale_tests = 0
    for (probe, view), row in zip(records, answers, strict=True):
        result = outcome(probe, row)
        group = categories["selection" if probe.case == "select" else "refusal"]
        group["total"] += 1
        group[result] += 1
        for key in metrics:
            metrics[key].append(row[key])
        if result in ("over_budget", "timeout", "error"):
            continue
        raw = row["output"]
        if result == "invalid":
            try:
                parse_action(raw, probe.revision, probe.controls)
            except ValueError as error:
                reasons[str(error)] += 1
            else:
                reasons["unexpected_report"] += 1
        try:
            index = resolve(*view, raw)
        except ValueError:
            if probe.case == "select" and result == "correct":
                raise ValueError("valid choice refused") from None
            continue
        if (probe.case != "select" or result != "correct"
                or list(probe.controls)[index] != probe.expected["element"]):
            raise ValueError("unexpected choice passed")
        accepted += 1
        items, layout, nonce = view
        try:
            resolve(items, layout, tag("later-view", nonce), raw)
        except ValueError:
            stale_tests += 1
        else:
            raise ValueError("choice passed again on stale evidence")
    return dict(packet_sha256=expected["suite_sha256"], by_task=categories,
                invalid_detail=reasons, eligible_choices=accepted, stale_rejections=stale_tests,
                recorded={k: distribution(v) for k, v in metrics.items()},
                browser_operations=0, inference_source="requires external verification")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("journal", type=Path)
    args = parser.parse_args()
    try:
        with args.journal.open("rb") as source:
            result = check(source)
    except (ValueError, OSError):
        parser.error("incomplete or invalid public selection evidence")
    print(json.dumps(result, sort_keys=True, indent=2))
