"""Offline stock/Armin comparison with operator-supplied runtime observations."""
import argparse
from hashlib import sha256
from io import BytesIO
import json
from pathlib import Path
import re

import planner_checkpoint as checkpoints
from planner_lab import FIXED, PINNED, line, read_nonce
from planner_selection_pair import SCHEDULE, compare_frozen, freeze
from planner_suite import compact


SCHEMA = "grove-nemotron-observation-v1"
TIMES = ("warmup_started_ns", "warmup_finished_ns", "before_ns", "after_ns")
FIELDS = {"schema", "sequence", "suite_sha256", "result_sha256", "warmup_sha256", "warmup_ok",
          "before", "after", *TIMES}
SETTINGS = PINNED | (set(FIXED) - {"schema"})


def require(condition):
    if not condition:
        raise ValueError("inconsistent Nemotron observations")


def compare(paths, nonce, observations):
    """Check and score the same bounded snapshots. These files cannot attest a live process."""
    snapshots = freeze(paths)
    headers = [line(BytesIO(data)) for data in snapshots]
    reference = checkpoints._capture(checkpoints.PROOF)
    checkpoints.check_headers(headers, reference)
    previous, warmup = 0, None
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
        require(line(stream) is None)

    report = compare_frozen(snapshots, nonce)
    report["scope"] = "selection only, supplied observations consistent, runtime identity not independently attested"
    report["observations"] = dict(schema=SCHEMA, blocks=len(headers), A="stock", B="armin")
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("results", type=Path, nargs=4, metavar="FILE")
    parser.add_argument("--batch", required=True, type=Path)
    parser.add_argument("--observations", required=True, type=Path)
    args = parser.parse_args()
    try:
        result = compare(args.results, read_nonce(args.batch), args.observations)
    except (KeyError, ValueError, OSError, RecursionError):
        parser.error("invalid checkpoint, observation or result evidence")
    print(json.dumps(result, indent=2, sort_keys=True))


if __name__ == "__main__":
    main()
