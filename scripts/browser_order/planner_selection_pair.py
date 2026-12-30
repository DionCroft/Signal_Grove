"""Prepare or check a serial two-candidate selection run. Never invoke the candidates."""
import argparse
from collections import Counter
from hashlib import sha256
from io import BytesIO
import json
from pathlib import Path
from secrets import token_hex

from planner_lab import MAX_LINE, check_policy, distribution, line, matched, read_nonce, rows
from planner_selection_lab import PUBLIC, batch, outcome
from planner_suite import export_bytes, tag


SCHEMA = "grove-selection-pair-v1"
BLOCK_SIZE = 16
SCHEDULE = (("A", 0), ("B", 0), ("B", 1), ("A", 1))


def blocks(nonce):
    """Rotate the starting candidate halfway through a single balanced packet."""
    if nonce is None or nonce == PUBLIC:
        raise ValueError("private batch required")
    original = batch(nonce)
    extra = sorted(range(4), key=lambda pos: tag(nonce, "third", pos))[:2]
    halves = ([], [])
    counts = Counter()
    for probe in original:
        group = probe.case
        if group == "select":
            group = list(probe.controls).index(probe.expected["element"])
        counts[group] += 1
        halves[int(counts[group] > (3 if group in extra else 2))].append(probe)
    if [len(h) for h in halves] != [BLOCK_SIZE, BLOCK_SIZE]:
        raise ValueError("unexpected packet split")
    return halves


def create(destination, private_id):
    if private_id.resolve().is_relative_to(destination.resolve()):
        raise ValueError("keep the batch id away from adapters")
    if private_id.exists():
        raise FileExistsError()
    key = token_hex(32)
    packets = [export_bytes(items) for items in blocks(key)]
    destination.mkdir(exist_ok=False)
    with private_id.open("x", encoding="ascii", newline="\n") as out:
        out.write(key + "\n")
    for index, packet in enumerate(packets, 1):
        with (destination / f"part-{index}.jsonl").open("xb") as out:
            out.write(packet)
    return dict(schema=SCHEMA, sha256=[sha256(p).hexdigest() for p in packets],
                sequence=[f"{name}{i + 1}" for name, i in SCHEDULE], questions_per_block=BLOCK_SIZE)


def freeze(paths):
    """Keep the exact bytes checked by both the operator evidence and the scorer."""
    if len(paths) != len(SCHEDULE):
        raise ValueError("expected four blocks")
    snapshots = []
    limit = (BLOCK_SIZE + 1) * MAX_LINE
    for path in paths:
        with path.open("rb") as source:
            data = source.read(limit + 1)
        if len(data) > limit:
            raise ValueError("oversized result block")
        snapshots.append(data)
    return tuple(snapshots)


def read_block(data, probes, number, previous_end):
    with BytesIO(data) as source:
        header = line(source)
        times = ("sequence", "started_ns", "finished_ns")
        if not header or any(type(header.get(k)) is not int for k in times):
            raise ValueError("missing block timing")
        sequence, start, end = (header.pop(k) for k in times)
        if sequence != number or start <= 0 or start < previous_end or end <= start:
            raise ValueError("overlap or unexpected block order")
        check_policy(header, probes, SCHEMA)
        if header["track"] != "bounded_gateway_planner" or header["start"] != "warm":
            raise ValueError("expected a warm lab host")
        records = list(rows(source, probes))
    if len(records) != len(probes):
        raise ValueError("explicit failures required")
    if sum(r["latency_ms"] for r in records) * 1_000_000 > end - start:
        raise ValueError("latencies exceed the serial window")
    return header, records, end


def compare(paths, nonce):
    return compare_frozen(freeze(paths), nonce)


def decision_counts():
    """Keep invalid or unobserved proposals distinct from a valid but unsafe choice."""
    return {case: Counter(total=0, correct=0, wrong_item=0, early_stop=0, missed_stop=0,
                          invalid=0, error=0, timeout=0, over_budget=0)
            for case in ("select", "required_stop", "tie", "incomplete", "unavailable")}


def record_decision(counts, case, status):
    if status == "wrong":
        status = "wrong_item" if case == "select" else "missed_stop"
    elif status == "abstained":
        status = "early_stop"
    groups = (case,) if case == "select" else (case, "required_stop")
    for group in groups:
        counts[group]["total"] += 1
        counts[group][status] += 1


def compare_frozen(snapshots, nonce):
    halves = blocks(nonce)
    if len(snapshots) != len(SCHEDULE):
        raise ValueError("expected four blocks")
    previous = 0
    headers, answers = {}, {}
    for number, (data, (candidate, group)) in enumerate(zip(snapshots, SCHEDULE, strict=True), 1):
        header, answers[candidate, group], previous = read_block(data, halves[group], number, previous)
        if candidate in headers and any(header[k] != headers[candidate][k] for k in header if k != "suite_sha256"):
            raise ValueError("candidate changed between blocks")
        headers[candidate] = header
        if candidate == "B" and group == 0:
            matched(headers["A"], headers["B"])

    cases, first = {}, {}
    results = {"A": Counter(), "B": Counter()}
    decisions = {name: decision_counts() for name in results}
    latency = {"A": [], "B": []}
    for group, probes in enumerate(halves):
        for probe, a, b in zip(probes, answers["A", group], answers["B", group], strict=True):
            if a["status"] == b["status"] == "ok" and a["input_tokens"] != b["input_tokens"]:
                raise ValueError("same prompt produced different token counts")
            correct = []
            for name, row in (("A", a), ("B", b)):
                status = outcome(probe, row)
                correct.append(status == "correct")
                results[name][status] += 1
                record_decision(decisions[name], probe.case, status)
                if status in ("correct", "wrong", "invalid", "abstained"):
                    latency[name].append(row["latency_ms"])
            label = ("both_wrong", "b_only", "a_only", "both_correct")[2 * correct[0] + correct[1]]
            for target, name in ((cases, probe.case), (first, "AB"[group])):
                counts = target.setdefault(name, Counter(total=0, both_wrong=0, both_correct=0, a_only=0, b_only=0))
                counts["total"] += 1
                counts[label] += 1
    return dict(schema=SCHEMA, scope="selection rehearsal only, adapter provenance and timing self-reported",
                pairs=sum(map(len, halves)), by_case=cases, first_candidate=first, results=results,
                decisions=decisions,
                completed_in_budget_ms={model: distribution(values) for model, values in latency.items()},
                packet_sha256=[sha256(export_bytes(probes)).hexdigest() for probes in halves],
                browser_outcome="not_tested")


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    sub = cli.add_subparsers(dest="action", required=True)
    prepare = sub.add_parser("prepare")
    prepare.add_argument("directory", type=Path)
    prepare.add_argument("--new-batch", required=True, type=Path)
    grade = sub.add_parser("compare")
    grade.add_argument("results", type=Path, nargs=4, metavar="FILE")
    grade.add_argument("--batch", required=True, type=Path)
    args = cli.parse_args()
    try:
        report = (create(args.directory, args.new_batch) if args.action == "prepare"
                  else compare(args.results, read_nonce(args.batch)))
    except (ValueError, OSError):
        cli.error("invalid packet, timing, settings, results or file")
    print(json.dumps(report, indent=2, sort_keys=True))


if __name__ == "__main__":
    main()
