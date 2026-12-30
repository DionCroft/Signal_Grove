"""Validate local, fixed-rate trial journals. No network, generated text, app storage or device access."""
import argparse
from collections import Counter
import json
from pathlib import Path
import re
from statistics import median
from uuid import UUID

from planner_action import strict_object
from verify_order import require


PACKET = "2b08299e6d06ceaee2f23c2654f775ce4e4ddf445253b9910e44ae79fff7b687"
MODELS = {
    "idle": None,
    "qwen": "74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db",
    "lfm3": "43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452",
}
LIBRARIES = {
    "rehearsal": "7a564b499aa8e479f6283ff251dce55f79cbe494057cde3009088294d2ac40f9",
    "unplugged": "97bfb9fc92a44855af0f209752434d635fe7028395ef838c33347b685c6edbb7",
}
HEALTH = {"baseline", "ready", "sample", "end", "disposed"}
STOP = {"background", "focus_lost", "multi_window", "cancelled", "screen_off", "external_power", "severe_thermal", "hot_battery",
        "low_memory", "load_memory", "low_battery", "brightness_changed", "monitor_error", "timeout",
        "unknown_power", "unknown_temperature", "unknown_thermal", "unknown_brightness", "auto_brightness",
        "workload_error", "late_slot"}


def read(path):
    with path.open("rb") as source:
        data = source.read(2**20)
    require(len(data) < 2**20 and data.endswith(b"\n"), "truncated or oversized journal")
    return [strict_object(line.decode("utf8"), 2048) for line in data.splitlines()]


def fields(row, names):
    require(set(row) == {"kind", "at_ms", *names.split()}, "unexpected fields")


def number(x, low, high):
    require(type(x) is int and low <= x <= high, "invalid measurement")


def header(row):
    fields(row, "schema id mode condition sdk duration_ms build packet library model")
    mode, name = row["mode"], row["condition"]
    require(row["kind"] == "start" and row["schema"] == "grove-sustain-v1", "wrong schema")
    require(mode in LIBRARIES and name in MODELS, "unknown trial")
    require(type(row["id"]) is str and str(UUID(row["id"], version=4)) == row["id"], "invalid run id")
    require(type(row["build"]) is str and re.fullmatch("[a-f0-9]{64}", row["build"]), "bad build")
    require(row["packet"] == PACKET and row["model"] == MODELS[name], "wrong packet or model")
    require(row["library"] == (None if name == "idle" else LIBRARIES[mode]), "wrong engine")
    duration = 90000 if mode == "rehearsal" else 1800000
    number(row["duration_ms"], duration, duration)
    number(row["sdk"], *((26, 26) if mode == "rehearsal" else (29, 99)))


def health(row):
    fields(row, "pss_kib available_kib low_memory level charge_uah temp_deci_c plugged charging "
                "thermal interactive brightness brightness_mode")
    number(row["pss_kib"], 1, 2**31-1)
    number(row["available_kib"], 0, 2**31-1)
    number(row["level"], 0, 100)
    require(type(row["low_memory"]) is bool and type(row["interactive"]) is bool, "bad device state")
    require(row["charging"] is None or type(row["charging"]) is bool, "bad power status")
    for key, low, high in (("charge_uah", 1, 2**31-1), ("temp_deci_c", -500, 1000), ("plugged", 0, 255),
                           ("thermal", 0, 6), ("brightness", 0, 255), ("brightness_mode", 0, 1)):
        if row[key] is not None:
            number(row[key], low, high)


def safe(row, real, brightness):
    require(row["interactive"] and row["level"] >= 20 and not row["low_memory"]
            and row["available_kib"] >= 524288, "invalid operating conditions")
    for key, limit in (("temp_deci_c", 410), ("thermal", 3)):
        value = row[key]
        require((not real and value is None) or (value is not None and value < limit), "unsafe or absent thermal data")
    if real:
        require(row["charging"] is False and row["plugged"] == 0, "external or unknown power")
        require(row["brightness_mode"] == 0 and brightness is not None and row["brightness"] == brightness,
                "unknown or changing brightness")


def slot(row, index, idle, ready):
    fields(row, "slot row start_ms status" + ("" if idle else " input_tokens sampled native_ns latency_ms first_ms"))
    number(row["slot"], index, index)
    expected = index - 50 if index >= 50 else index % 32
    number(row["row"], expected, expected)
    target = ready + index * 30000
    number(row["start_ms"], target, target + 1000)
    span = row["at_ms"] - row["start_ms"]
    number(span, 0, target + 25000 - row["start_ms"])
    if idle:
        require(row["status"] == "idle", "idle control contains work")
        return
    require(row["status"] in ("ok", "limit", "empty"), "unknown call outcome")
    number(row["input_tokens"], 1, 1024)
    number(row["sampled"], 1, 128)
    number(row["latency_ms"], 1, span)
    number(row["native_ns"], 1, (row["latency_ms"] + 1) * 1000000)
    if row["first_ms"] is not None:
        number(row["first_ms"], 0, row["latency_ms"])
    require(row["status"] != "ok" or row["first_ms"] is not None, "missing first visible text")
    require(row["status"] != "empty" or row["first_ms"] is None, "unexpected first visible text")
    require(row["status"] != "limit" or row["sampled"] == 128, "bad token limit")


def timing(calls):
    # Generation counts include the EOS draw. Count token limits separately.
    valid = [r for r in calls if r["status"] == "ok"]
    return dict(outcomes=dict(Counter(r["status"] for r in calls)),
                median_first_ms=median(r["first_ms"] for r in valid) if valid else None,
                median_latency_ms=median(r["latency_ms"] for r in valid) if valid else None,
                sampled_per_decode_s=round(sum(r["sampled"] for r in valid) * 1e9 /
                                           sum(r["native_ns"] for r in valid), 3) if valid else None)


def check(rows):
    require(2 <= len(rows) <= 1024, "incomplete or oversized run")
    previous = 0
    for row in rows:
        number(row["at_ms"], previous, 2100000)
        previous = row["at_ms"]
        require(type(row["kind"]) is str, "unknown event")
    first, last = rows[0], rows[-1]
    header(first)
    fields(last, "reason")
    require(last["kind"] == "finish", "no terminal event")
    finished = last["reason"] == "finished"
    require(finished or last["reason"] in STOP, "invalid outcome")
    mode, condition = first["mode"], first["condition"]
    real = mode == "unplugged"
    result = dict(condition=condition, mode=mode, outcome=last["reason"], trial_ms=last["at_ms"])
    events = [r["kind"] for r in rows[1:-1] if r["kind"] != "sample" and r["kind"] != "slot"]
    require(events in (["baseline", "ready", "end", "disposed"], ["baseline", "ready", "disposed"],
                       ["baseline", "disposed"], ["disposed"]), "invalid lifecycle")
    require(rows[-2]["kind"] == "disposed", "missing memory after engine close")
    readings, calls, marks = [], [], {}
    for row in rows[1:-1]:
        kind = row["kind"]
        if kind == "slot":
            require("ready" in marks and "end" not in marks, "action outside trial")
            slot(row, len(calls), condition == "idle", marks["ready"]["at_ms"])
            calls.append(row)
        else:
            require(kind in HEALTH and (kind != "sample" or "baseline" in marks), "unknown sample")
            health(row)
            readings.append(row)
            if kind != "sample":
                marks[kind] = row
    require(len(calls) <= first["duration_ms"] // 30000, "extra trial slots")
    result.update(sampled_peak_kib=max(r["pss_kib"] for r in readings), disposed_kib=readings[-1]["pss_kib"],
                  slots=len(calls), samples=len(readings))
    if not finished:
        return result
    require("end" in marks and len(calls) * 30000 == first["duration_ms"], "missing steady work")
    ready, end = marks["ready"], marks["end"]
    zero = ready["at_ms"]
    number(end["at_ms"] - zero, first["duration_ms"], first["duration_ms"] + 2000)
    number(zero, 0, 180000)
    number(last["at_ms"] - end["at_ms"], 0, 10000)
    for a, b in zip(readings, readings[1:]):
        require(b["at_ms"] - a["at_ms"] <= 6000, "gap in health readings")
    for row in readings:
        safe(row, real, ready["brightness"])
    if condition != "idle":
        require(readings[0]["available_kib"] >= (1194 if condition == "qwen" else 2258) * 1024, "load memory")
    during = readings[readings.index(ready):readings.index(end)+1]
    result.update(ready_kib=ready["pss_kib"], baseline_kib=readings[0]["pss_kib"], timing=timing(calls),
                  min_free_kib=min(r["available_kib"] for r in readings))
    if not real:
        return result
    charges = [r["charge_uah"] for r in during]
    valid = None not in charges and all(a >= b for a, b in zip(charges, charges[1:])) and charges[0] > charges[-1]
    minutes = []
    for minute in range(30):
        data = [r for r in during if (r["at_ms"] - zero) // 60000 == minute]
        minutes.append(dict(minute=minute + 1, min_free_kib=min(r["available_kib"] for r in data),
                            peak_kib=max(r["pss_kib"] for r in data), level=data[-1]["level"],
                            charge_uah=data[-1]["charge_uah"], peak_thermal=max(r["thermal"] for r in data),
                            peak_temp_deci_c=max(r["temp_deci_c"] for r in data),
                            **timing(calls[minute*2:minute*2+2])))
    return dict(result, minutes=minutes, first_five=timing(calls[:10]), last_five=timing(calls[-10:]),
                level_drop=ready["level"] - end["level"], drain_uah=charges[0] - charges[-1] if valid else None)


def series(paths):
    """Three repetitions of each condition, counterbalanced. Other environmental checks are external."""
    require(len(paths) == 9, "expected nine runs")
    conditions = ("idle", "qwen", "lfm3")
    expected = conditions + conditions[1:] + conditions[:1] + conditions[2:] + conditions[:2]
    seen, hardware = set(), set()
    starts = {"baseline": [], "ready": []}
    runs = []
    for path, name in zip(paths, expected, strict=True):
        rows = read(path)
        summary = check(rows)
        first = rows[0]
        require(first["id"] not in seen, "duplicate run")
        seen.add(first["id"])
        require(summary["mode"] == "unplugged" and summary["outcome"] == "finished"
                and summary["condition"] == name, "wrong order, rehearsal or interrupted trial")
        hardware.add((first["build"], first["sdk"], rows[1]["brightness"]))
        for event in starts:
            starts[event].append(next(r for r in rows if r["kind"] == event))
        runs.append(summary)
    require(len(hardware) == 1, "unmatched device build or brightness")
    for readings in starts.values():
        for key, tolerance in (("level", 5), ("temp_deci_c", 20), ("thermal", 0)):
            values = [r[key] for r in readings]
            require(max(values) - min(values) <= tolerance, "unmatched initial conditions")
    by_model = {}
    for name in conditions[1:]:
        above_idle = []
        for start in (0, 3, 6):
            block = {r["condition"]: r["drain_uah"] for r in runs[start:start+3]}
            above_idle.append(None if block[name] is None or block["idle"] is None
                              else block[name] - block["idle"])
        by_model[name] = dict(per_block_uah=above_idle,
                              median_uah=median(above_idle) if None not in above_idle else None)
    return dict(scope="journal_only", drain_above_idle=by_model, runs=runs)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("journal", type=Path, nargs="+", help="one journal or nine ordered runs with --series")
    parser.add_argument("--series", action="store_true")
    args = parser.parse_args()
    try:
        if args.series:
            result = series(args.journal)
        else:
            require(len(args.journal) == 1, "expected one journal")
            result = check(read(args.journal[0]))
    except (AssertionError, ValueError, TypeError, KeyError, OSError, AttributeError):
        parser.error("invalid or incomplete local trial")
    print(json.dumps(result, sort_keys=True))
    return 0 if args.series or result["outcome"] == "finished" else 2


if __name__ == "__main__":
    raise SystemExit(main())
