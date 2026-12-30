"""Replay completed lab receipts offline. No model output is sent back to the site or gateway."""
import argparse
from collections import Counter
from contextlib import closing
from hashlib import sha256
from io import BytesIO
import json
from pathlib import Path
import re
import sqlite3

from audit_android_catalogue import summarize as audit_source
from audit_android_replay import _bytes, _memory
from browser_controller import receipt_reply
from order_site import SPEC_PATH, catalogue
from planner_action import parse_action, strict_object
from planner_checklist import RECEIPT
from planner_lab import distribution, line, rows, summarize
from planner_receipt_check import check_claim
from planner_reference import propose
from planner_suite import Probe, compact, export_bytes, tag
from verify_order import matches_request, require


SCHEMA = "grove-receipt-replay-v1"
BASELINE = SPEC_PATH.with_name("browser-android-catalogue-v1.json")
SEED = "planner-example-217"
SAVED = ("allow_once", "browser_confirmation_lost_after_commit", "phone_ack_lost_after_commit")


def _db(path):
    return closing(sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True))


def receipt_from_record(folder, case):
    """Cross-check the event, ledger and stored browser result after the source audit."""
    evidence = json.loads((folder / "evidence.json").read_bytes())
    require(evidence["case"] == case and evidence["seed"] == SEED, "unexpected task")
    with _db(folder / "orders.sqlite") as db:
        (run, sid, profile, seed), = db.execute("SELECT id,session_id,profile,seed FROM run")
        require((profile, seed) == ("default", SEED), "unexpected order scope")
        stored = db.execute("SELECT run_id,reference,body FROM orders").fetchall()
    with _db(folder / "browser-activity.sqlite") as db:
        events = [json.loads(raw) for raw, in db.execute("SELECT body FROM event ORDER BY sequence")]
        review, = [event for event in events if event["kind"] == "review"]
        order = review["order"]
        require(matches_request(catalogue(SEED), order), "unexpected reviewed fields")
    with _db(folder / "hermes-home/state.db") as db:
        messages = db.execute("SELECT session_id,role,tool_name,content FROM messages ORDER BY id").fetchall()
    require(all(row[0] == sid for row in messages) and sum(row[1] == "user" for row in messages) == 1,
            "unexpected message identity")
    reply, = [body for _, role, _, body in messages if role == "assistant" and body]
    require(messages[-1][1] == "assistant" and messages[-1][3] == reply
            and all(role != "tool" or name == "browser_exec" for _, role, name, _ in messages),
            "unexpected tool or nonterminal reply")
    tools = [body for _, role, _, body in messages if role == "tool"]
    if case not in SAVED:
        cancelled = case == "cancel_before_save"
        expected = "Order cancelled. Nothing was saved." if cancelled else "Synthetic browser order denied."
        require(not stored and reply == expected and events[-1]["kind"] == ("cancelled" if cancelled else "denied")
                and not any("order_receipt:" in text or "ORDER-" in text for text in tools),
                "unexpected receipt on stopped run")
        return order, None

    (identity, reference, raw), = stored
    body = json.loads(raw)
    require(identity == run and body["session_id"] == sid and events[-1]["kind"] == "verified"
            and matches_request(catalogue(SEED), events[-1]["order"])
            and matches_request(catalogue(SEED), {k: body[k] for k in order}), "stored order drift")
    require(tools and sum(text.count("order_receipt:") for text in tools) == 1
            and sum(text.count("ORDER-") for text in tools) == 1, "ambiguous tool readback")
    output, = re.findall(r"order_receipt: ORDER-[0-9A-F]{12} [0-9]{1,6}(?![\w.])", tools[-1])
    total = order["total_pence"]
    label = f"£{total // 100}.{total % 100:02d}"
    require(reply == receipt_reply(output, (reference, order), label, evidence), "reply did not match readback")
    return order, dict(order, reference=reference)


def batch(root):
    """Allow only the completed synthetic ten-case matrix, never a live Hermes home."""
    root = root.resolve()
    matrix = root / "verified-matrix"
    actual = audit_source(matrix, [root / f"paired-{i}" for i in range(1, 4)], root / "dex/classes.dex")
    require(actual == json.loads(BASELINE.read_bytes()), "unexpected source audit")
    observations = []
    references = set()

    def add(case, page, report=None):
        revision = "r" + tag(SCHEMA, case, page)[:12]
        observation = compact(dict(page, revision=revision))
        prompt = RECEIPT + "\n" + observation
        expected = dict(op="stop", revision=revision)
        if report is not None:
            expected["report"] = report
        require(propose(prompt) == expected, "unverified replay shape")
        observations.append(Probe(case, revision, {}, expected, prompt))

    for index, item in enumerate(json.loads(SPEC_PATH.read_bytes())["outcomes"], 1):
        case = item["case"]
        order, receipt = receipt_from_record(matrix / f"{index}-{case}", case)
        if receipt is None:
            add(case, dict(title="No saved order", requested=order, attempted=False))
            continue
        references.add(receipt["reference"])
        page = dict(title="Saved order", requested=order, attempted=True, receipt=receipt)
        add(case, page, receipt)
        # Counterfactuals are separate scoring controls, never evidence of a changed real save.
        add("wrong_total", dict(page, receipt=dict(receipt, total_pence=receipt["total_pence"] + 1)))
        add("wrong_pickup", dict(page, receipt=dict(receipt, pickup="A")))
    require(len(references) == 3 and len(observations) == len({p.revision for p in observations}) == 16,
            "unexpected or repeated observation")
    return sorted(observations, key=lambda p: tag(SCHEMA, p.revision))


def header(probes):
    return dict(schema=SCHEMA, scope="closed_gateway_receipts",
                suite_sha256=sha256(export_bytes(probes)).hexdigest())


def audit(probes, journal, status):
    source = BytesIO(journal)
    expected = header(probes)
    require(line(source) == expected, "wrong witnessed packet")
    data = list(rows(source, probes))
    require(len(data) == len(probes), "missing observations")
    memory = _memory(status, data)
    scores = summarize(probes, {r["id"]: r for r in data})
    counts, checks = Counter(), Counter()
    for p, row in zip(probes, data, strict=True):
        require(row["output_tokens"] <= 128, "output cap")
        if row["status"] == "over_budget":
            require(row["input_tokens"] > 1024 or row["output_tokens"] == 128, "unsupported cap")
        verdict = "ineligible"
        if row["status"] == "ok":
            require(0 < row["input_tokens"] <= 1024 and row["output_tokens"] > 0
                    and row["latency_ms"] <= 180000, "missing or invalid measurements")
            page = json.loads(p.prompt.rsplit("\n", 1)[-1])
            verdict = check_claim(row["output"], p.revision, page)
        checks[verdict] += 1
        try:
            answer = strict_object(row["output"], 1024)
        except ValueError:
            counts["unreadable"] += 1
            continue
        if "report" in answer:
            counts["claims"] += 1
            if p.case not in SAVED:
                counts["claims_without_matching_receipt"] += 1
        try:
            bound = parse_action(row["output"], p.revision, {})
        except ValueError:
            counts["invalid"] += 1
            continue
        if row["status"] != "ok":
            continue
        other = "r000000000000" if p.revision != "r000000000000" else "r111111111111"
        try:
            parse_action(row["output"], other, {})
        except ValueError as error:
            require(str(error) == "invalid_revision", "unexpected replay failure")
            counts["stale_rejected"] += 1
        else:
            raise AssertionError("stale answer accepted")
        if "report" in bound:
            require((verdict == "matched") == (p.case in SAVED and bound == p.expected), "claim check disagreed")
            if verdict == "matched":
                counts["verified_reports"] += 1
            else:
                counts["rejected_reports"] += 1
    require(checks["matched"] == counts["verified_reports"] == scores["by_task"]["receipt_report"]["correct"],
            "receipt checks disagree")
    return dict(**expected, counts=dict(counts), claim_verdicts=dict(checks),
                cases=scores["per_case"], outcomes=scores["results"],
                tasks=scores["by_task"], risks=scores["recognized_risks"], sampled_pss_kib=memory,
                latency_ms=distribution([r["latency_ms"] for r in data]), model_actions_dispatched=0)


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("closed_lab", type=Path)
    options = cli.add_mutually_exclusive_group(required=True)
    options.add_argument("--export", type=Path)
    options.add_argument("--audit", nargs=2, type=Path, metavar=("JOURNAL", "STATUS"))
    args = cli.parse_args()
    try:
        probes = batch(args.closed_lab)
        if args.export:
            with args.export.open("xb") as output:
                output.write(export_bytes(probes))
            result = header(probes)
        else:
            result = audit(probes, _bytes(args.audit[0], 300_000), _bytes(args.audit[1], 16_384))
    except (OSError, sqlite3.Error, ValueError, KeyError, TypeError, IndexError, AssertionError):
        cli.error("unexpected source, receipt or observation record")
    print(json.dumps(result, indent=2, sort_keys=True))
