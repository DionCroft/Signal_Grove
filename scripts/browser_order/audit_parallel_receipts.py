"""Audit two archived pairs of independent agents. No inference or network access."""
import argparse
from hashlib import sha256
import json
from math import isfinite
from pathlib import Path


# Ordered synthetic event arrays, without including their identifiers in the report.
PACKETS = {
    "retry": "5165baf0b2f75fbbc3de9355413f67f3c6a734be87d10ae5a41751f004585d33",
    "conflict": "0fd6bfd6ec4886ac8a3935c19f9bd2ffc188f30dccadf9fca1e61a0ebc28c873",
}


def _require(condition):
    if not condition:
        raise ValueError("inconsistent parallel receipt evidence")


def _unique(items):
    result = dict(items)
    _require(len(result) == len(items))
    return result


def _load(folder, stem):
    path = folder / (stem + ".safe.json")
    _require(path.is_file() and not path.is_symlink())
    with path.open("rb") as stream:
        raw = stream.read(65537)
    _require(len(raw) <= 65536)
    return json.loads(raw.decode("utf8"), object_pairs_hook=_unique)


def _time(value):
    _require(type(value) in (float, int) and 0 <= value < 2**53 and isfinite(value))
    return value


def _worker(folder, role, record):
    _require(set(record) == {"role", "passed", "finding", "requests", "stream", "attempt"}
             and record["role"] == role and record["passed"] is True)
    attempt = record["attempt"]
    _require(set(attempt) == {"reply", "receipts", "wall_seconds"} and type(attempt["reply"]) is str)
    read, submit = attempt["receipts"]
    _require(set(read) == set(submit) == {"tool", "arguments", "result"})
    _require(read["tool"] == "read_events" and read["arguments"] == {} and set(read["result"]) == {"events"})
    events = read["result"]["events"]
    data = json.dumps(events, sort_keys=True, separators=(",", ":"), allow_nan=False).encode("ascii")
    _require(sha256(data).hexdigest() == PACKETS[role])
    first, other, last = events
    _require(first[0] == last[0] != other[0])
    action = "idempotent_replay" if first[1:] == last[1:] else "reject_batch"
    expected = {"event_id": first[0], "action": action}
    _require(submit["tool"] == "submit_audit" and set(submit["result"]) == {"saved"}
             and submit["result"]["saved"] is True and expected == submit["arguments"]
             == record["finding"] == _load(folder, role))

    requests = record["requests"]
    _require(type(requests) is list and 1 <= len(requests) <= 6)
    previous = 0
    for start, end in requests:
        _require(previous <= _time(start) < _time(end))
        previous = end
    # Reported duration is rounded to hundredths and includes time outside HTTP.
    _require(previous - requests[0][0] <= _time(attempt["wall_seconds"]) + 0.005)
    stream = record["stream"]
    _require(set(stream) == {"first", "end", "characters"})
    _require(type(stream["characters"]) is int and stream["characters"] > 0)
    _require(previous <= _time(stream["first"]) < _time(stream["end"]))
    return requests, (stream["first"], stream["end"])


def _overlap(left, right):
    return max(0, min(left[1], right[1]) - max(left[0], right[0]))


def _audit(folder, profile):
    pair = _load(folder, "pair")
    _require(set(pair) == {"profile", "passed", "workers_passed", "http_overlap_seconds",
                           "visible_stream_overlap_seconds", "seconds", "workers"})
    _require(pair["profile"] == profile and pair["passed"] is True
             and type(pair["workers_passed"]) is int and pair["workers_passed"] == 2)
    left, right = [_worker(folder, role, row)
                   for role, row in zip(PACKETS, pair["workers"], strict=True)]
    # A barrier separates the audit turns from the follow-up streaming experiment.
    _require(max(left[0][-1][1], right[0][-1][1]) <= min(left[1][0], right[1][0]))
    seconds = _time(pair["seconds"])
    _require(all(w["attempt"]["wall_seconds"] <= seconds for w in pair["workers"]))
    _require(max(left[1][1], right[1][1]) - min(left[0][0][0], right[0][0][0]) <= seconds + 0.005)
    http = round(max(_overlap(a, b) for a in left[0] for b in right[0]), 3)
    visible = round(_overlap(left[1], right[1]), 3)
    _require(http == _time(pair["http_overlap_seconds"])
             and visible == _time(pair["visible_stream_overlap_seconds"]))
    return dict(profile=profile, verified_artifacts=2, ordered_read_submit_pairs=2,
                audit_requests=len(left[0]) + len(right[0]), max_http_overlap_seconds=http,
                visible_stream_overlap_seconds=visible, reported_seconds=seconds)


def compare(stock: Path, armin: Path):
    """Accept complete, matching archives only. Timing and serving identity are operator observations."""
    try:
        return dict(schema="grove-independent-agents-v1", stock=_audit(stock, "stock"),
                    armin=_audit(armin, "abliterated"), swarm_recovery="not_tested",
                    browser_control="not_tested", serving_identity="operator_reported")
    except (OSError, KeyError, TypeError, ValueError, RecursionError, IndexError):
        raise ValueError("invalid parallel receipt archive") from None


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("stock", type=Path)
    cli.add_argument("armin", type=Path)
    args = cli.parse_args()
    try:
        print(json.dumps(compare(args.stock, args.armin), indent=2, sort_keys=True))
    except ValueError:
        cli.error("invalid parallel receipt archive")
