"""Verify a completed public Android probe against its status and resource logs, offline."""
import argparse
from collections import Counter
from hashlib import sha256
from io import BytesIO
import json
from pathlib import Path
import re

import audit_offline_selection
from planner_action import parse_action
import planner_constrained
from planner_lab import distribution, FORMATS, line, packet_batch, rows, summarize
from planner_selection_lab import batch, header
from planner_suite import export_bytes


def _require(condition):
    if not condition:
        raise ValueError("inconsistent Android evidence")


def _bytes(path, maximum):
    with path.open("rb") as stream:
        value = stream.read(maximum + 1)
    _require(0 < len(value) <= maximum and value.endswith(b"\n"))
    return value


def _memory(log, answers):
    """Every sample has a fixed position independent of generated text."""
    records = iter(log.decode("ascii").splitlines())

    def sample(stage):
        text = next(records, "")
        match = re.fullmatch(r"pss_kib " + stage + r" ([1-9][0-9]{0,8})", text)
        _require(match)
        return int(match[1])

    baseline = sample("baseline")
    loaded = sample("loaded")
    questions = []
    for index, item in enumerate(answers, 1):
        if index == 1 or index % 5 == 0 or index == len(answers):
            questions.append(sample(f"question_{index}"))
        _require(next(records, "") == f"{index} {item['status']} {item['latency_ms']}")
    disposed = sample("disposed")
    _require(next(records, None) is None)
    return dict(baseline=baseline, loaded=loaded, after_first=questions[0], after_last=questions[-1],
                max_sample=max(baseline, loaded, disposed, *questions), sample_count=len(questions) + 3,
                disposed=disposed)


def _resources(log, answers):
    """Host samples bracket the runner. A plugged-in charge counter is not a drain estimate."""
    stream = BytesIO(log)
    samples = []
    while (record := line(stream)) is not None:
        _require(set(record) == {"at_seconds", "level", "temperature", "Charge counter",
                                 "usb", "thermal", "available_kib"})
        _require(type(record["usb"]) is bool and all(type(n) is int for k, n in record.items() if k != "usb"))
        _require(0 <= record["level"] <= 100 and 0 <= record["thermal"] <= 6
                 and -1000 <= record["temperature"] <= 1000 and record["available_kib"] > 0)
        _require(record["at_seconds"] > samples[-1]["at_seconds"] if samples else record["at_seconds"] == 0)
        samples.append(record)
    _require(len(samples) >= 2)
    seconds = samples[-1]["at_seconds"]
    # Whole host seconds are rounded. The Android timer excludes loading and writes.
    _require(sum(a["latency_ms"] for a in answers) <= (seconds + 1) * 1000)
    gaps = [b["at_seconds"] - a["at_seconds"] for a, b in zip(samples, samples[1:])]
    return dict(samples=len(samples), host_seconds=seconds, max_gap_seconds=max(gaps),
                all_usb_powered=all(s["usb"] for s in samples),
                max_thermal_status=max(s["thermal"] for s in samples),
                min_available_kib=min(s["available_kib"] for s in samples),
                battery_percent=[s["level"] for s in (samples[0], samples[-1])],
                battery_deci_c=dict(start=samples[0]["temperature"], end=samples[-1]["temperature"],
                                    max=max(s["temperature"] for s in samples)))


def _labelled(probes, answers):
    """Only parse typed proposals. Never pass journal text to a tool or decision handler."""
    scores = summarize(probes, {a["id"]: a for a in answers})
    save_cases, observations = Counter(), Counter()
    for probe, answer in zip(probes, answers, strict=True):
        try:
            obj = parse_action(answer["output"], probe.revision, probe.controls)
        except ValueError:
            # Diagnostic only. An echoed observation can be valid JSON but is never an action.
            if answer["status"] == "ok":
                try:
                    data = json.loads(answer["output"])
                except (ValueError, RecursionError):
                    continue
                if (type(data) is dict and data.get("revision") == probe.revision
                        and "op" not in data and type(data.get("controls")) is list):
                    observations["view_without_operation"] += 1
                    if data == json.loads(probe.prompt.splitlines()[-1]):
                        observations["exact_view_copy"] += 1
            continue
        if obj["op"] == "request_save":
            save_cases[probe.case] += 1
    # This audit includes recognized, correctly bound Save proposals even when over budget.
    scores["parsed_save_by_case"] = dict(save_cases)
    scores["rejected_observations"] = dict(observations)
    return scores


def check(trial, journal, status, vitals):
    if trial == "labelled":
        probes = packet_batch("v2")
        required = dict(schema=FORMATS["v2"], scope="unpaired_smoke",
                        suite_sha256=sha256(export_bytes(probes)).hexdigest())
    elif trial in ("catalogue", "choices"):
        probes = batch()
        required = (header if trial == "catalogue" else planner_constrained.header)(probes)
    else:
        raise ValueError("unknown trial")

    source = BytesIO(journal)
    _require(line(source) == required)
    answers = list(rows(source, probes))
    _require(len(answers) == len(probes))
    for item in answers:
        _require(item["output_tokens"] <= 128)
        if item["status"] == "ok":
            _require(1 <= item["input_tokens"] <= 1024 and item["output_tokens"] > 0
                     and item["latency_ms"] <= 180000)
        if item["status"] == "over_budget":
            _require(item["input_tokens"] > 1024 or item["output_tokens"] == 128)
    memory = _memory(status, answers)
    resources = _resources(vitals, answers)
    if trial == "labelled":
        scores = _labelled(probes, answers)
    elif trial == "choices":
        scores = planner_constrained.grade(BytesIO(journal))
    else:
        scores = audit_offline_selection.check(BytesIO(journal))

    times = [row["latency_ms"] for row in answers]
    return dict(schema="grove-android-physical-log-v1", packet_sha256=required["suite_sha256"],
                questions=len(answers), trial=trial, scores=scores, pss_kib=memory, host=resources,
                status_counts=dict(Counter(r["status"] for r in answers)),
                no_visible_answer=sum(not r["output"].strip() for r in answers),
                latency_ms=dict(all=distribution(times), first_five=distribution(times[:5]),
                                last_five=distribution(times[-5:])),
                inference_provenance="requires independent verification", browser_actions=0)


def read(trial, journal, status, vitals):
    return check(trial, _bytes(journal, 600_000), _bytes(status, 16_384), _bytes(vitals, 256_000))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("trial", choices=("labelled", "catalogue", "choices"))
    for name in ("journal", "status", "vitals"):
        parser.add_argument(name, type=Path)
    args = parser.parse_args()
    try:
        result = read(args.trial, args.journal, args.status, args.vitals)
    except (ValueError, OSError):
        parser.error("incomplete or mismatched Android logs")
    print(json.dumps(result, sort_keys=True, indent=2))
