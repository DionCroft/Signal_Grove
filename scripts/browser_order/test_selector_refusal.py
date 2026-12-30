"""Run an incorrect or stale synthetic choice through the isolated catalogue boundary."""
import argparse
from contextlib import closing
import json
from pathlib import Path
import sqlite3
import sys
from unittest.mock import patch

import gateway_order
from planner_selection import reference_choice
from planner_suite import compact
from verify_order import require


def refused(prompt, case):
    view = json.loads(prompt.splitlines()[-1])
    if case == "wrong":
        green, = [r for r in view["rows"] if r["description"] == "Green notebook"]
        return compact(dict(op="choose", revision=view["revision"], element=green["id"]))
    require(case == "stale", "unexpected refusal case")
    proposal = json.loads(reference_choice(prompt))
    require(proposal["op"] == "choose", "no unique control winner")
    last = proposal["revision"][-1]
    proposal["revision"] = proposal["revision"][:-1] + ("1" if last == "0" else "0")
    return compact(proposal)


def run(args, case):
    folder = args.scratch.resolve() / case
    argv = ["gateway_order.py", "--hermes-source", str(args.hermes_source),
            "--chromium", str(args.chromium), "--scratch", str(folder),
            "--case", "allow_once", "--reference-selector", "--seed", "planner-example-217"]
    with (patch.object(sys, "argv", argv),
          patch.object(gateway_order, "reference_choice", side_effect=lambda p: refused(p, case)) as select,
          patch.object(gateway_order, "review_script", side_effect=AssertionError("dispatched review"))):
        try:
            gateway_order.main()
        except ValueError as error:
            if str(error) != "selection_refused":
                raise
        else:
            raise AssertionError("selection was not refused")
        select.assert_called_once()
    trial = folder / "1-allow_once"
    with closing(sqlite3.connect((trial / "orders.sqlite").as_uri() + "?mode=ro", uri=True)) as db:
        counts = {table: db.execute(f"SELECT count(*) FROM {table}").fetchone()[0]
                  for table in ("review", "submissions", "orders")}
        require(all(value == 0 for value in counts.values()), "a refused choice affected the site")
    with closing(sqlite3.connect((trial / "browser-activity.sqlite").as_uri() + "?mode=ro", uri=True)) as db:
        events = [json.loads(row[0])["kind"] for row in db.execute("SELECT body FROM event ORDER BY sequence")]
        require(events == ["received", "gateway_started", "catalogue"], "unexpected progress before refusal")
    print(compact(dict(case=case, proposals=1, catalogue_observed=True, **counts)), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--hermes-source", type=Path, required=True)
    parser.add_argument("--chromium", type=Path, required=True)
    parser.add_argument("--scratch", type=Path, required=True)
    options = parser.parse_args()
    for name in ("wrong", "stale"):
        run(options, name)
