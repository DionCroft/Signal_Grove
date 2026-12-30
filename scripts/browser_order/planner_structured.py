"""Output-shape diagnostic. Reuse the *identical* field and receipt packet and scoring rules."""
from hashlib import sha256
import json
from pathlib import Path
import sys

from planner_extract import batch, export_bytes
from planner_lab import line, rows, summarize


SCHEMA = "grove-extract-structured-v1"


def header(probes):
    return dict(schema=SCHEMA, scope="structured_fields_and_receipt",
                suite_sha256=sha256(export_bytes(probes)).hexdigest())


def grade(source):
    probes = batch()
    expected = header(probes)
    if line(source) != expected:
        raise ValueError("unmatched structured extraction packet")
    return dict(**expected, **summarize(probes, {row["id"]: row for row in rows(source, probes)}))


def example_bytes():
    """Positive controls for the separate vocabulary test. Keep outside the inference process."""
    lines = []
    for probe in batch():
        expected = probe.expected
        result = {key: expected[key] for key in ("op", "revision", "element", "value", "report") if key in expected}
        if "report" in result:
            result["report"] = dict(sorted(result["report"].items()))
        if result != expected:
            raise ValueError("unexpected public fields")
        lines.append(json.dumps(result, separators=(",", ":")) + "\n")
    return "".join(lines).encode("ascii")


if __name__ == "__main__":
    if len(sys.argv) != 3 or sys.argv[1] != "examples":
        raise SystemExit("Usage: planner_structured.py examples <new output file>")
    with Path(sys.argv[2]).open("xb") as out:
        out.write(example_bytes())
