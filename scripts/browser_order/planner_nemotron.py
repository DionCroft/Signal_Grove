"""Offline stock/Armin comparison with operator-supplied runtime observations."""
import argparse
from hashlib import sha256
from io import BytesIO
import json
from pathlib import Path
import re

import planner_checkpoint as checkpoints
from planner_lab import FIXED, PINNED, line, read_nonce
from planner_selection_pair import SCHEDULE, blocks, compare_frozen, freeze
from planner_suite import compact


SCHEMA = "grove-nemotron-observation-v1"
TIMES = ("warmup_started_ns", "warmup_finished_ns", "before_ns", "after_ns")
FIELDS = {"schema", "sequence", "suite_sha256", "result_sha256", "warmup_sha256", "warmup_ok",
          "before", "after", *TIMES}
SETTINGS = PINNED | (set(FIXED) - {"schema"})


def require(condition):
    if not condition:
        raise ValueError("inconsistent Nemotron observations")


REQUEST_SCHEMA = "grove-nemotron-request-v1"
REQUEST_FIELDS = {"schema", "sequence", "position", "suite_sha256", "prompt_sha256", "response_sha256",
                  "effective_sha256", "request_id", "context_id", "started_ns", "finished_ns", "attempts",
                  "fresh_context", "fallback"}


def _digest(record):
    return sha256(compact(record).encode("ascii")).hexdigest()


def _verify_requests(requests, snapshots, nonce, effective):
    """Reconcile a separate dispatch trace with the exact bytes already scored."""
    halves = blocks(nonce)
    seen = set()
    count = 0
    with requests.open("rb") as stream:
        for data, (_, half), identity in zip(snapshots, SCHEDULE, effective, strict=True):
            source = BytesIO(data)
            header = line(source)
            previous = header["started_ns"]
            for position, probe in enumerate(halves[half], 1):
                response = line(source)
                event = line(stream)
                require(event and event.keys() == REQUEST_FIELDS and event["schema"] == REQUEST_SCHEMA)
                require(all(type(event[k]) is int for k in
                            ("sequence", "position", "started_ns", "finished_ns", "attempts")))
                require(event["attempts"] == 1 and event["fresh_context"] is True and event["fallback"] is False)
                require(event["sequence"] == header["sequence"] and event["position"] == position)
                require(event["suite_sha256"] == header["suite_sha256"] and event["effective_sha256"] == identity)
                require(event["prompt_sha256"] == sha256(probe.prompt.encode("utf8")).hexdigest())
                require(response and response["id"] == probe.revision and event["response_sha256"] == _digest(response))
                for field in ("request_id", "context_id"):
                    token = event[field]
                    require(type(token) is str and re.fullmatch("[0-9a-f]{32}", token)
                            and token != "0" * 32 and token not in seen)
                    seen.add(token)
                start, end = event["started_ns"], event["finished_ns"]
                require(previous <= start < end <= header["finished_ns"])
                require((end - start) // 1_000_000 == response["latency_ms"])
                previous = end
                count += 1
            require(line(source) is None)
        require(line(stream) is None and count == 64)
    return count


def compare(paths, nonce, observations, requests=None):
    """Check and score the same bounded snapshots. These files cannot attest a live process."""
    snapshots = freeze(paths)
    headers = [line(BytesIO(data)) for data in snapshots]
    reference = checkpoints._capture(checkpoints.PROOF)
    checkpoints.check_headers(headers, reference)
    previous, warmup = 0, None
    effective = []
    with observations.open("rb") as stream:
        for header, data, (candidate, _) in zip(headers, snapshots, SCHEDULE, strict=True):
            row = line(stream)
            require(row is not None and row.keys() == FIELDS and row["schema"] == SCHEMA)
            require(type(row["sequence"]) is int and row["sequence"] == header["sequence"])
            require(row["result_sha256"] == sha256(data).hexdigest()
                    and row["suite_sha256"] == header.get("suite_sha256"))
            require(row["warmup_ok"] is True and type(row["warmup_sha256"]) is str
                    and re.fullmatch("[0-9a-f]{64}", row["warmup_sha256"]))
            require(warmup is None or warmup == row["warmup_sha256"])
            warmup = row["warmup_sha256"]
            require(all(type(row[k]) is int for k in TIMES)
                    and type(header.get("started_ns")) is int and type(header.get("finished_ns")) is int)
            require(0 < row["warmup_started_ns"] < row["warmup_finished_ns"] <= row["before_ns"]
                    <= header["started_ns"] < header["finished_ns"] <= row["after_ns"]
                    and previous <= row["warmup_started_ns"])
            previous = row["after_ns"]

            variant = "stock" if candidate == "A" else "armin"
            checkpoint = reference["candidates"][variant]
            require((checkpoint["repository"], checkpoint["revision"]) == checkpoints.CANDIDATES[variant])
            require(SETTINGS <= header.keys())
            expected = {**checkpoint, **{k: header[k] for k in SETTINGS}}
            # Compare canonical JSON so true cannot stand in for 1.
            require(compact(row["before"]) == compact(expected) == compact(row["after"]))
            effective.append(_digest(row["before"]))
        require(line(stream) is None)

    report = compare_frozen(snapshots, nonce)
    report["scope"] = "selection only, supplied observations consistent, runtime identity not independently attested"
    report["observations"] = dict(schema=SCHEMA, blocks=len(headers), A="stock", B="armin")
    if requests is not None:
        count = _verify_requests(requests, snapshots, nonce, effective)
        report["observations"].update(request_schema=REQUEST_SCHEMA, verified_requests=count)
    else:
        report["scope"] = "selection rehearsal only, no per-request observations"
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("results", type=Path, nargs=4, metavar="FILE")
    parser.add_argument("--batch", required=True, type=Path)
    parser.add_argument("--observations", required=True, type=Path)
    parser.add_argument("--requests", type=Path, help="Separate dispatch trace for all 64 measured requests")
    args = parser.parse_args()
    try:
        result = compare(args.results, read_nonce(args.batch), args.observations, args.requests)
    except (KeyError, ValueError, OSError, RecursionError):
        parser.error("invalid checkpoint, observation or result evidence")
    print(json.dumps(result, indent=2, sort_keys=True))


if __name__ == "__main__":
    main()
