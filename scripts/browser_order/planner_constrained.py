"""Export or grade the separate, constrained public selection replay offline."""
import argparse
from hashlib import sha256
from io import BytesIO
import json
from pathlib import Path

import audit_offline_selection
from planner_lab import line, rows
import planner_selection_lab as original
from planner_suite import compact


SCHEMA = "grove-constrained-v1"


def choices(probe):
    return [f"{probe.revision}.{element}" for element in (*probe.controls, "stop")]


def question(probe):
    task, pricing, _, refusal, view = probe.prompt.splitlines()
    condition, delimiter, _ = refusal.partition(", return only ")
    if not delimiter:
        raise ValueError("unsupported selection prompt")
    offered = choices(probe)
    prompt = "\n".join((
        task, pricing,
        'Return only a JSON array with exactly one offered string, ["<revision>.<row id>"].',
        condition + ', return only ["<revision>.stop"].',
        "Offered strings = " + compact(offered),
        view,
    ))
    return dict(id=probe.revision, prompt=prompt, choices=offered)


def export_bytes(probes):
    return "".join(compact(question(p)) + "\n" for p in probes).encode("ascii")


def header(probes):
    return dict(schema=SCHEMA, scope="selection_only", suite_sha256=sha256(export_bytes(probes)).hexdigest())


def action(probe, raw):
    """Map a complete singleton response to the old grader's format. Never recover partial data."""
    if type(raw) is not str or len(raw) > 1024:
        return ""
    try:
        if len(raw.encode("utf-8")) > 1024:
            return ""
        answer = json.loads(raw)
    except (ValueError, RecursionError):
        return ""
    if type(answer) is not list or len(answer) != 1 or answer[0] not in choices(probe):
        return ""
    element = answer[0].split(".")[1]
    if element == "stop":
        return compact(dict(op="stop", revision=probe.revision))
    return compact(dict(op="choose", revision=probe.revision, element=element))


def grade(source):
    probes = original.batch()
    expected = header(probes)
    if line(source) != expected:
        raise ValueError("unmatched constrained packet")

    # Reuse the original budget checks and independent verifier in memory. Never
    # persist converted proposals or label a constrained result as an original run.
    journal = BytesIO()
    journal.write((compact(original.header(probes)) + "\n").encode("ascii"))
    by_id = {p.revision: p for p in probes}
    for row in rows(source, probes):
        row["output"] = action(by_id[row["id"]], row["output"])
        journal.write((compact(row) + "\n").encode("ascii"))
    journal.seek(0)
    result = original.evaluate(journal, probes)
    result.update(expected)
    result["audit"] = "incomplete"
    if not result["results"]["missing"]:
        journal.seek(0)
        audit = audit_offline_selection.check(journal)
        result["audit"] = {k: audit[k] for k in (
            "by_task", "eligible_choices", "stale_rejections", "recorded", "browser_operations",
            "inference_source",
        )}
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("export", "grade"))
    parser.add_argument("file", type=Path, help="fresh packet path for export or recorded JSONL for grade")
    args = parser.parse_args()
    try:
        if args.command == "export":
            probes = original.batch()
            with args.file.open("xb") as target:
                target.write(export_bytes(probes))
            result = header(probes)
        else:
            with args.file.open("rb") as source:
                result = grade(source)
    except (ValueError, OSError):
        parser.error("invalid constrained packet, journal or file")
    print(compact(result))


if __name__ == "__main__":
    main()
