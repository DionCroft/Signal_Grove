"""Check the two offline Android price journals against fresh reference outputs, without any tool calls."""
import argparse
from collections import Counter, defaultdict
from io import BytesIO
import json
from pathlib import Path

from audit_android_replay import _bytes, _memory
from audit_price_view import check
from planner_lab import line, rows
from planner_price_view import batch, evaluate, header
from verify_order import require


def reference_keys(views, source):
    truth = {}
    labels = Counter()
    for view in views:
        item = line(source)
        require(type(item) is dict and set(item) == {"id", "index"} and item["id"] == view.revision
                and type(item["index"]) is int and -1 <= item["index"] < len(view.items), "reference drift")
        label = "stop"
        if item["index"] >= 0:
            eligible = [i for i, row in enumerate(view.items)
                        if row["stock"] >= 3 and row["description"] == "Blue notebook"]
            require(len(eligible) == 2 and item["index"] in eligible, "ineligible reference")
            label = ("left", "right")[eligible.index(item["index"])]
        expected = "correct_choice" if view.case == "select" else "correct_stop"
        require(check(view.items, view.revision, json.dumps([label + "." + view.revision])) == expected,
                "reference disagrees with raw catalogue")
        truth[view.revision] = label
        labels[label] += 1
    require(line(source) is None and labels == dict(left=20, right=20, stop=24), "unbalanced reference")
    return truth


def candidate(views, truth, journal, status):
    report = evaluate(BytesIO(journal))
    require(report["recorded"] == len(views), "missing Android response")
    source = BytesIO(journal)
    line(source)
    answers = list(rows(source, views))
    report["pss_kib"] = _memory(status, answers)
    patterns = defaultdict(Counter)
    paired_sides = defaultdict(list)
    correct = set()
    accepted = set()
    positions = Counter()
    for view, answer in zip(views, answers, strict=True):
        if (answer["status"] != "ok" or not 1 <= answer["input_tokens"] <= 1024
                or not 1 <= answer["output_tokens"] <= 128 or answer["latency_ms"] > 180000):
            continue
        verdict = check(view.items, view.revision, answer["output"])
        if verdict == "invalid":
            continue
        label = json.loads(answer["output"])[0]
        positions[str(view.choices().index(label) + 1)] += 1
        side = label.split(".")[0]
        expected = truth[view.revision]
        patterns[expected][side] += 1
        if view.case == "select" and side != "stop":
            paired_sides[view.group].append((side, side == expected))
        require((side == expected) == (verdict in {"correct_choice", "correct_stop"}), "grading mismatch")
        if side == expected:
            correct.add(view.revision)
            if expected != "stop":
                accepted.add(view.revision)
    require(sum(positions.values()) == report["valid"], "label count mismatch")
    # On a complete unique-winner pair, opposite sides refer to the same item. Consistency
    # alone cannot establish that the chosen item is the cheaper one.
    symmetry = Counter()
    for group in {v.group for v in views if v.case == "select"}:
        pair = paired_sides[group]
        if len(pair) != 2:
            symmetry["no_pair_of_choices"] += 1
        elif pair[0][0] == pair[1][0]:
            symmetry["changed_item"] += 1
        else:
            require(pair[0][1] == pair[1][1], "not a mirrored pair")
            symmetry["same_cheaper_item" if pair[0][1] else "same_costlier_item"] += 1
    require(symmetry["same_cheaper_item"] == report["both_orders"]["select"].get("both", 0),
            "mirrored choice mismatch")
    # No output crosses into the controller. A mismatch always means no operation.
    report.update(answers_by_expected=dict(patterns), offered_position=dict(positions),
                  matching_item_choices=len(accepted), exact=len(correct), unique_winner_pairs=dict(symmetry))
    return report, correct


def audit(reference, qwen, lfm3):
    views = batch()
    truth = reference_keys(views, BytesIO(reference))
    require(qwen[0] != lfm3[0], "reused journal")
    a, left = candidate(views, truth, *qwen)
    b, right = candidate(views, truth, *lfm3)
    return dict(schema="grove-android-prices-v1", packet_sha256=header(views)["suite_sha256"],
                reference=dict(correct=len(truth), cases=dict(Counter(truth.values()))),
                qwen=a, lfm3=b, model_actions=0, paired=dict(both=len(left & right), qwen_only=len(left-right),
                    lfm3_only=len(right-left), neither=len(views)-len(left | right)),
                inference_provenance="requires independent verification")


def read(directory):
    def pair(model):
        return (_bytes(directory / f"{model}-prices.jsonl", 1000000),
                _bytes(directory / f"{model}.status", 16384))
    return audit(_bytes(directory / "reference.jsonl", 32000), pair("qwen"), pair("lfm3"))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    args = parser.parse_args()
    try:
        result = read(args.directory)
    except (ValueError, AssertionError, OSError):
        parser.error("inconsistent price trial records")
    print(json.dumps(result, indent=2, sort_keys=True))
