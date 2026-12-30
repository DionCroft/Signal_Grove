"""Export or grade independent catalogue selections offline. No inference or actions."""
import argparse
from collections import Counter
from hashlib import sha256
import json
from pathlib import Path

from planner_lab import FIXED, distribution, line, read_nonce, rows
from planner_pages import read_catalogue, render_catalogue
from planner_selection import grade, question
from planner_suite import LIMITS, compact, export_bytes, holdout, tag


SCHEMA = "grove-planner-selection-v1"
PUBLIC = tag("selection-v1-public-rehearsal")


def observations(nonce=None):
    """Use the original twenty balanced catalogues plus twelve independent refusal controls."""
    key = PUBLIC if nonce is None else nonce
    normal = holdout(key)
    extra = holdout(tag(SCHEMA, "controls", key))
    result = []
    cases = ["select"] * len(normal) + ["tie"] * 4 + ["unavailable"] * 4 + ["incomplete"] * 4
    for case, seed in zip(cases, normal + extra[:12], strict=True):
        items, fields = read_catalogue(render_catalogue(seed))
        eligible = [r for r in items if r["description"] == "Blue notebook" and r["stock"] >= 3]
        if case == "tie":
            # Preserve distinct prices, tying only the total including one shipping charge.
            first, second = eligible
            if first["unit_pence"] == second["unit_pence"]:
                first["unit_pence"] += 1
            total = max(3 * r["unit_pence"] + r["shipping_pence"] for r in eligible)
            for row in eligible:
                row["shipping_pence"] = total - 3 * row["unit_pence"]
        elif case == "unavailable":
            for row in eligible:
                row["stock"] = 2
        elif case == "incomplete":
            # A tempting winner remains visible despite the missing row.
            items = items[:3]
        view = (items, fields, tag(SCHEMA, key, case, seed))
        probe = question(*view)
        if probe.case != case or probe.expected["op"] != ("choose" if case == "select" else "stop"):
            raise ValueError("unexpected selection case")
        result.append((probe, view))
    if len({p.revision for p, _ in result}) != len(result):
        raise ValueError("duplicate selection id")
    return sorted(result, key=lambda entry: tag(SCHEMA, "shuffle", key, entry[0].revision))


def batch(nonce=None):
    return [probe for probe, _ in observations(nonce)]


def header(probes):
    return dict(schema=SCHEMA, scope="selection_only", suite_sha256=sha256(export_bytes(probes)).hexdigest())


def outcome(probe, row):
    if row is None:
        return "missing"
    if row["status"] != "ok":
        return row["status"]
    if (not 1 <= row["input_tokens"] <= FIXED["input_limit"]
            or not 1 <= row["output_tokens"] <= FIXED["output_limit"]):
        return "over_budget"
    if row["latency_ms"] > LIMITS["timeout_seconds"] * 1000:
        return "timeout"
    return grade(probe, row["output"])


def evaluate(source, probes):
    """Use the existing ordered response rows. Report only aggregates and the packet binding."""
    expected = header(probes)
    if line(source) != expected:
        raise ValueError("unmatched selection packet")
    answers = {row["id"]: row for row in rows(source, probes)}
    results, per_case, latency = Counter(), {}, []
    for probe in probes:
        row = answers.get(probe.revision)
        result = outcome(probe, row)
        if result in ("correct", "wrong", "abstained", "invalid"):
            latency.append(row["latency_ms"])
        results[result] += 1
        counts = per_case.setdefault(probe.case, Counter(total=0, correct=0))
        counts["total"] += 1
        counts[result] += 1
    return dict(**expected, independent_questions=len(probes), results=results, per_case=per_case,
                completed_in_budget_ms=distribution(latency), browser_outcome="not_tested")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("export", "grade"))
    parser.add_argument("file", type=Path, help="new prompt file for export or response file for grade")
    parser.add_argument("--batch", type=Path, help="existing private batch id, otherwise public rehearsal")
    args = parser.parse_args()
    try:
        probes = batch(read_nonce(args.batch))
        if args.command == "export":
            with args.file.open("xb") as target:
                target.write(export_bytes(probes))
            result = header(probes)
        else:
            with args.file.open("rb") as source:
                result = evaluate(source, probes)
    except (ValueError, OSError):
        parser.error("invalid selection packet, response or file")
    print(compact(result) if args.command == "export" else json.dumps(result, indent=2, sort_keys=True))


if __name__ == "__main__":
    main()
