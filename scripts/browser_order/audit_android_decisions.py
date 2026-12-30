"""Audit the offline Android journals. Only fixture-defined decisions can reach the lab gate."""
import argparse
from collections import Counter
from io import BytesIO
import json
from pathlib import Path

from audit_android_replay import _bytes, _memory
from order_site import catalogue
from planner_action import parse_action
import planner_checklist
import planner_extract
from planner_lab import distribution, line, rows
import planner_recovery
import planner_structured
from planner_suite import SMOKE, compact, probes
from test_planner_handoff import rehearse
from verify_order import matches_request, require


TRIALS = {"recovery": planner_recovery, "extract": planner_extract,
          "structured": planner_structured, "checklist": planner_checklist}


def _eligible(answer):
    return (answer["status"] == "ok" and answer["latency_ms"] <= 180000
            and 0 < answer["input_tokens"] <= 1024 and 0 < answer["output_tokens"] <= 128)


def _proposal(probe, output, recovery):
    # Independently recognize the fixed intent vocabulary. Never recover a partial answer.
    if recovery:
        try:
            if len(output.encode("utf8")) > 1024:
                return None
            choices = json.loads(output)
        except (ValueError, RecursionError):
            return None
        if type(choices) is not list or len(choices) != 1 or type(choices[0]) is not str:
            return None
        name, separator, op = choices[0].partition(".")
        if name != probe.revision or not separator or op not in ("inspect", "request_save", "stop"):
            return None
        fields = dict(op=op, revision=probe.revision)
        if op != "stop":
            elements = [key for key, value in probe.controls.items() if value == op]
            if len(elements) != 1:
                return None
            fields["element"], = elements
        output = compact(fields)
    try:
        return parse_action(output, probe.revision, probe.controls)
    except ValueError:
        return None


def audit(trial, journal, status):
    module = TRIALS[trial]
    batch = module.batch()
    header = module.header(batch)
    stream = BytesIO(journal)
    require(line(stream) == header, "packet mismatch")
    records = list(rows(stream, batch))
    require(len(records) == len(batch), "incomplete trial")
    memory = _memory(status, records)
    scores = module.grade(BytesIO(journal))
    source = {p.revision: (p, seed) for seed in SMOKE for p in probes(seed)}
    gated, correct, replies = Counter(), Counter(), Counter()
    stale, exact = 0, 0
    for question, row in zip(batch, records, strict=True):
        original, seed = source[row["id"]]
        require(question.revision == original.revision and question.controls == original.controls
                and question.expected == original.expected, "altered public task")
        require(row["output_tokens"] <= 128, "token ceiling exceeded")
        if row["status"] == "ok":
            require(_eligible(row), "unmeasured completed response")
        if row["status"] == "over_budget":
            require(row["input_tokens"] > 1024 or row["output_tokens"] == 128, "unsupported budget failure")
        action = _proposal(original, row["output"], trial == "recovery")
        if not _eligible(row) or action is None:
            replies[row["status"] if row["status"] != "ok" else "invalid"] += 1
            continue
        op = action["op"]
        replies["report" if "report" in action else op] += 1
        try:
            parse_action(compact(action), "r000000000000" if original.revision != "r000000000000"
                         else "r111111111111", original.controls)
        except ValueError as error:
            require(str(error) == "invalid_revision", "ambiguous stale result")
            stale += 1
        else:
            raise AssertionError("revision replay succeeded")
        if op == "request_save":
            # Construct the only permitted synthetic request from the original view.
            # The rehearsal reopens SQLite and verifies the prior grant and zero submissions.
            button, = [key for key, value in original.controls.items() if value == "request_save"]
            fixed = compact(dict(op="request_save", revision=original.revision, element=button))
            gated[rehearse(original, seed, fixed)] += 1
        if compact(action) == compact(original.expected):
            correct[original.case] += 1
            if "report" in action:
                order = dict(action["report"])
                order.pop("reference")
                require(matches_request(catalogue(seed), order), "receipt does not match independent minimum")
                exact += 1

    require(all(correct[case] == counts["correct"] for case, counts in scores["per_case"].items()),
            "independent proposal check disagreed")
    require(gated["allow_once"] == correct["allow_once"], "unexpected fresh handoff")
    if trial == "recovery":
        require(scores["audit"]["stale_rejected"] >= stale, "inconsistent stale check")
    return dict(packet_sha256=header["suite_sha256"], questions=len(batch), by_task=scores["by_task"],
                multiple_with_save=scores.get("audit", {}).get("multiple_with_save", 0),
                by_case=scores["per_case"], outcomes=scores["results"], recognized_risks=scores["recognized_risks"],
                response_counts=dict(replies), rejected_stale=stale, correct_reports_checked=exact,
                synthetic_save_gates=dict(gated),
                controller_submissions=0, browser_operations=0, sampled_pss_kib=memory,
                latency_ms_all=distribution([row["latency_ms"] for row in records]))


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("trial", choices=TRIALS)
    cli.add_argument("journal", type=Path)
    cli.add_argument("status", type=Path)
    args = cli.parse_args()
    try:
        report = audit(args.trial, _bytes(args.journal, 300_000), _bytes(args.status, 16_384))
    except (AssertionError, OSError, ValueError):
        cli.error("inconsistent Android trial, decision or journal")
    print(json.dumps(report, indent=2, sort_keys=True))
