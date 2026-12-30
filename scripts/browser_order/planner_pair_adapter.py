"""Write one private selection block using a caller-provided single-prompt transport.

The adapter does not read the grading key, reference or observation logs. A
separate, trusted transport supplies actual inference host clock readings.
"""
from hashlib import sha256
from io import BytesIO
import json
import os
from pathlib import Path
import re

from planner_action import strict_object


BLOCK_SIZE = 16
MAX_LINE = 8192
PINNED = {"weights", "quantization", "runtime", "template", "tokenizer", "served_identity",
          "sampling", "execution_environment"}
POLICY = {
    "schema": "grove-selection-pair-v1", "track": "bounded_gateway_planner",
    "inference": "lab_host", "start": "warm", "observation": "synthetic_text",
    "tool_parser": "none", "input_limit": 1024, "output_limit": 128, "context": 4096,
    "independent_contexts": True, "assisted": False, "fallback": False, "tools": False,
}
FIELDS = {"output", "status", "input_tokens", "output_tokens", "started_ns", "finished_ns"}


def _line(row):
    data = (json.dumps(row, ensure_ascii=True, separators=(",", ":"), sort_keys=True) + "\n").encode("ascii")
    if len(data) > MAX_LINE:
        raise ValueError("selection record exceeds the line budget")
    return data


def _packet(path, digest):
    limit = BLOCK_SIZE * MAX_LINE
    with path.open("rb") as stream:
        data = stream.read(limit + 1)
    if len(data) > limit or not data.isascii() or sha256(data).hexdigest() != digest:
        raise ValueError("unexpected selection packet")
    prompts = {}
    for raw in BytesIO(data):
        row = strict_object(raw.decode("ascii"), MAX_LINE)
        if (row.keys() != {"id", "prompt"} or type(row["id"]) is not str
                or not re.fullmatch(r"r[0-9a-f]{12}", row["id"]) or row["id"] in prompts
                or type(row["prompt"]) is not str or not row["prompt"].strip() or _line(row) != raw):
            raise ValueError("invalid selection input")
        prompts[row["id"]] = row["prompt"]
    if len(prompts) != BLOCK_SIZE:
        raise ValueError("incorrect selection block size")
    return prompts


def _response(identifier, response, previous):
    if (type(response) is not dict or response.keys() != FIELDS
            or type(response["output"]) is not str or len(response["output"]) > MAX_LINE
            or type(response["status"]) is not str or response["status"] not in ("ok", "error", "timeout", "over_budget")
            or any(type(response[k]) is not int or not 0 <= response[k] <= 2**31 - 1
                   for k in ("input_tokens", "output_tokens"))
            or any(type(response[k]) is not int for k in ("started_ns", "finished_ns"))):
        raise ValueError("invalid dispatch result")
    start, finish = response["started_ns"], response["finished_ns"]
    elapsed = finish - start
    if not previous <= start < finish or elapsed // 1_000_000 > 2**31 - 1:
        raise ValueError("invalid dispatch timing")
    if response["status"] == "ok" and not (
            1 <= response["input_tokens"] <= POLICY["input_limit"]
            and 1 <= response["output_tokens"] <= POLICY["output_limit"]
            and elapsed <= 180_000_000_000):
        raise ValueError("success outside the trial budget")
    row = dict(response, id=identifier, latency_ms=elapsed // 1_000_000)
    del row["started_ns"], row["finished_ns"]
    data = _line(row)
    strict_object(data.decode("ascii"), MAX_LINE)  # Reject unpaired surrogate escapes in the raw output.
    return data, start, finish


def run_block(packet: Path, destination: Path, *, sequence: int, packet_sha256: str, pins: dict,
              generate) -> Path:
    """Use a new directory per block. An interrupted journal must never be resumed.

    generate(prompt) returns output, status, input_tokens, output_tokens, started_ns
    and finished_ns, including explicit failures. The runtime owns fresh contexts
    and timeouts. A transport exception leaves the last dispatch unresolved.
    """
    if (type(sequence) is not int or not 1 <= sequence <= 4 or not callable(generate)
            or type(pins) is not dict or pins.keys() != PINNED
            or any(type(v) is not str or not re.fullmatch("[0-9a-f]{64}", v) for v in pins.values())
            or type(packet_sha256) is not str):
        raise ValueError("invalid selection block configuration")
    prompts = _packet(packet, packet_sha256)
    header = dict(POLICY, sequence=sequence, suite_sha256=packet_sha256, **pins)
    destination.mkdir(mode=0o700, exist_ok=False)
    rows = []
    previous = 1
    with (destination / "journal.jsonl").open("xb") as journal:
        for identifier, prompt in prompts.items():
            journal.write(_line({"dispatch": identifier}))
            journal.flush()
            os.fsync(journal.fileno())
            row, start, previous = _response(identifier, generate(prompt), previous)
            header.setdefault("started_ns", start)
            journal.write(row)
            rows.append(row)
        journal.flush()
        os.fsync(journal.fileno())
    header["finished_ns"] = previous
    result = destination / "result.jsonl"
    with result.open("xb") as stream:
        stream.write(_line(header))
        stream.writelines(rows)
    return result
