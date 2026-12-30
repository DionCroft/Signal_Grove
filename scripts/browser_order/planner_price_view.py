"""Offline counterbalanced price comparisons. No action interface or inference service."""
import argparse
from collections import Counter, defaultdict
from dataclasses import dataclass
from hashlib import sha256
import json
from pathlib import Path

from planner_lab import distribution, line, rows
from planner_selection_lab import observations
from planner_suite import compact, tag
from verify_order import require

SCHEMA = "grove-price-comparison-v1"
SCOPE = "calculator_assisted_price_only"
SIDES = ("left", "right", "stop")
PUBLIC = tag(SCHEMA, "android-independent-01")


@dataclass(frozen=True)
class View:
    revision: str
    group: int
    case: str
    items: list
    offset: int

    def choices(self):
        rotated = SIDES[self.offset:] + SIDES[:self.offset]
        return [side + "." + self.revision for side in rotated]

    def prompt(self):
        # Reconstruct the same arithmetic independently in the Android launcher.
        totals = [str(3 * item["unit_pence"] + item["shipping_pence"]) for item in self.items
                  if item["description"] == "Blue notebook" and item["stock"] >= 3]
        left, right = (totals + ["missing", "missing"])[:2]
        return "\n".join((
            "Pick the cheaper of two offers for three blue notebooks. Prices already include shipping.",
            "If fewer than 4 rows were checked, either offer is missing, or prices tie, choose stop.",
            f"Rows checked: {len(self.items)} of 4. Left: {left}. Right: {right}.",
            "Answer with a JSON array containing exactly one of these strings: " + compact(self.choices()),
        ))

    def record(self):
        # No expected choice, trial category, pair ID or provider input is sent.
        data = [[r["description"], r["stock"], r["unit_pence"], r["shipping_pence"]] for r in self.items]
        return dict(id=self.revision, prices=data, choices=self.choices(),
                    prompt_sha256=sha256(self.prompt().encode("ascii")).hexdigest())


def batch():
    result = []
    for group, (probe, (items, _, _)) in enumerate(observations(PUBLIC)):
        for mirror in (False, True):
            shown = list(reversed(items)) if mirror else items
            revision = "r" + tag(SCHEMA, probe.revision, shown)[:12]
            result.append(View(revision, group, probe.case, shown, group % 3))
    require(len({v.revision for v in result}) == 64, "expected 32 distinct pairs")
    # Keep offer label order fixed within a pair. A positional shortcut cannot pass both winning views.
    return sorted(result, key=lambda view: tag("mix", SCHEMA, view.revision))


def export_bytes(views):
    return "".join(compact(view.record()) + "\n" for view in views).encode("ascii")


def header(views):
    return dict(schema=SCHEMA, scope=SCOPE, suite_sha256=sha256(export_bytes(views)).hexdigest())


def evaluate(source):
    from audit_price_view import check

    views = batch()
    require(line(source) == header(views), "wrong price packet")
    answers = {row["id"]: row for row in rows(source, views)}
    per_case, pairs, labels = defaultdict(Counter), defaultdict(list), defaultdict(Counter)
    latency, stale, valid = [], 0, 0
    tokens = {"input_tokens": [], "output_tokens": []}
    for view in views:
        row = answers.get(view.revision)
        result = "missing"
        if row is not None:
            result = row["status"]
            if result == "ok":
                if row["latency_ms"] > 180000:
                    result = "timeout"
                elif not (1 <= row["input_tokens"] <= 1024 and 1 <= row["output_tokens"] <= 128):
                    result = "over_budget"
                else:
                    result = check(view.items, view.revision, row["output"])
                    latency.append(row["latency_ms"])
                    for field in tokens:
                        tokens[field].append(row[field])
                    if result != "invalid":
                        valid += 1
                        other = next(v for v in views if v.group == view.group and v != view)
                        require(check(other.items, other.revision, row["output"]) == "invalid",
                                "reused price decision")
                        stale += 1
                        labels[view.case][json.loads(row["output"])[0].split(".")[0]] += 1
        per_case[view.case][result] += 1
        pairs[(view.case, view.group)].append(result)
    counts = defaultdict(Counter)
    for (case, _), pair in pairs.items():
        require(len(pair) == 2, "incomplete price pair")
        success = "correct_choice" if case == "select" else "correct_stop"
        counts[case]["both" if pair.count(success) == 2 else "one" if success in pair else "neither"] += 1
    return dict(scope=SCOPE, views=len(views), recorded=len(answers), outcomes=dict(per_case),
                both_orders=dict(counts), labels=dict(labels), valid=valid, stale_rejected=stale,
                latency_ms=distribution(latency), tokens={k: distribution(v) for k, v in tokens.items()},
                browser_actions=0)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("export", "grade"))
    parser.add_argument("file", type=Path)
    args = parser.parse_args()
    if args.command == "export":
        probes = batch()
        with args.file.open("xb") as target:
            target.write(export_bytes(probes))
        print(compact(header(probes)))
    else:
        with args.file.open("rb") as source:
            print(json.dumps(evaluate(source), sort_keys=True, indent=2))
