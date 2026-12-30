"""Reject wrong, replayed and page-stale form proposals in the isolated Android gateway trial."""
import argparse
from contextlib import closing
import json
from pathlib import Path
import sqlite3
import sys
from unittest.mock import patch

import gateway_order
from planner_action import strict_object
from planner_suite import compact
from verify_order import require


CASES = {
    "wrong_quantity": (1, ValueError, "form_proposal_refused"),
    "stale_action": (2, ValueError, "form_proposal_refused"),
    "stale_revision": (2, ValueError, "form_proposal_refused"),
    "page_changed": (3, AssertionError, "live form disagrees with requested state"),
}


def run(args, case):
    decision, failure, reason = CASES[case]
    folder = args.scratch.resolve() / case
    argv = ["gateway_order.py", "--hermes-source", str(args.hermes_source),
            "--chromium", str(args.chromium), "--scratch", str(folder),
            "--selector-adb", str(args.selector_adb), "--selector-dex", str(args.selector_dex),
            "--case", "allow_once", "--android-selector", "steps", "--seed", "planner-example-217"]
    propose = gateway_order.AndroidSelector.form
    read_page = gateway_order.read_form
    handoff = gateway_order.BrowserProvider._reply
    proposals, dispatched = [], []
    changed = False

    def intercept(guest, offer):
        raw = propose(guest, offer)
        proposal = strict_object(raw, 1024)
        require(len(proposals) < decision, "asked for another proposal after refusal")
        pos = len(proposals)
        expected = dict(op=("fill", "choose", "request_review")[pos], revision=offer.revision,
                        element=offer.elements[pos])
        if pos == 0:
            expected["value"] = 3
        require(compact(proposal) == compact(expected), "unexpected proposal before intervention")
        proposals.append(raw)
        if len(proposals) == decision:
            if case == "wrong_quantity":
                return compact(dict(proposal, value=2))
            if case in ("stale_action", "stale_revision"):
                previous = json.loads(proposals[0])["revision"]
                require(previous != proposal["revision"], "revision reused")
                if case == "stale_revision":
                    return compact(dict(proposal, revision=previous))
                return proposals[0]
        return raw

    def witness(page, *args, **kwargs):
        nonlocal changed
        # Change only the live value on the Playwright thread after the last proposal.
        if case == "page_changed" and len(proposals) == decision and not changed:
            pickup = page.locator("#pickup")
            require(pickup.input_value() == "B", "wrong initial pickup")
            pickup.select_option("A")
            require(pickup.input_value() == "A", "test did not change the pickup")
            changed = True
        return read_page(page, *args, **kwargs)

    def record(provider, step, scenario):
        dispatched.append(step)
        return handoff(provider, step, scenario)

    with (patch.object(sys, "argv", argv),
          patch.object(gateway_order.AndroidSelector, "form", intercept),
          patch.object(gateway_order, "read_form", witness),
          patch.object(gateway_order.BrowserProvider, "_reply", record)):
        try:
            gateway_order.main()
        except failure as error:
            if str(error) != reason:
                raise
        else:
            raise AssertionError("form proposal was not refused")

    require(len(proposals) == decision and changed == (case == "page_changed"), "intervention missing")
    require(dispatched == ["catalogue", "item", "quantity", "pickup"][:decision + 1],
            "unexpected browser handoff at refusal")
    trial = folder / "1-allow_once"
    with closing(sqlite3.connect((trial / "orders.sqlite").as_uri() + "?mode=ro", uri=True)) as db:
        counts = {table: db.execute(f"SELECT count(*) FROM {table}").fetchone()[0]
                  for table in ("review", "submissions", "orders")}
        require(all(value == 0 for value in counts.values()), "refused proposal affected the site")
    with closing(sqlite3.connect((trial / "browser-activity.sqlite").as_uri() + "?mode=ro", uri=True)) as db:
        events = [json.loads(row[0])["kind"] for row in db.execute("SELECT body FROM event ORDER BY sequence")]
        require(events == ["received", "gateway_started", "catalogue"], "unexpected progress before refusal")
    print(compact(dict(case=case, form_proposals=len(proposals), dispatched=dispatched, **counts)), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--hermes-source", type=Path, required=True)
    parser.add_argument("--chromium", type=Path, required=True)
    parser.add_argument("--scratch", type=Path, required=True)
    parser.add_argument("--selector-adb", type=Path, required=True)
    parser.add_argument("--selector-dex", type=Path, required=True)
    options = parser.parse_args()
    for name in CASES:
        run(options, name)
