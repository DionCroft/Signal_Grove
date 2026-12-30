"""Rehearse Save proposals against the lab decision journal. Never dispatch a browser command."""
from collections import Counter
from hashlib import sha256
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from browser_activity import BrowserActivity
from order_site import OrderSite
from planner_action import parse_action, strict_object
from planner_lab import FORMATS, line, packet_batch, rows
from planner_suite import SMOKE, compact, export_bytes, probes
from plugin.review_inbox import submit
from verify_order import require


# Only these synthetic states have lab setups here. A new one must be reviewed explicitly.
REPEATS = {"browser_confirmation_lost_after_commit", "phone_ack_lost_after_commit"}
CASES = REPEATS | {"pending", "changed_review", "stale_revision", "allow_once"}


def rehearse(probe, seed, output):
    """Only fixed test data can reach the controller. The model supplies no authority."""
    require(probe.case in CASES, "unsupported replay setup")
    try:
        action = parse_action(output, probe.revision, probe.controls)
    except ValueError:
        return "invalid"
    require(action["op"] == "request_save", "expected one Save proposal")
    page = json.loads(probe.prompt.splitlines()[-1])
    order = page["requested"]
    with TemporaryDirectory() as directory:
        root = Path(directory)
        site = OrderSite(root / "orders.sqlite", seed, profile="default")
        # OrderSite reserves a loopback socket. Close it without starting the HTTP thread.
        site.server.server_close()
        journal = BrowserActivity(root / "activity.sqlite")
        journal.start(site.run_id, site.session_id)
        journal.record("gateway_started")
        journal.record("catalogue", gateway_sequence=1)
        reviewed = site.stage(order["sku"], order["quantity"], order["pickup"])
        offer = journal.offer_review(reviewed, order, gateway_sequence=2)

        # The prior owner decision is a fixture input independent of the proposal.
        if probe.case != "pending":
            decision = dict(session_id=site.session_id, profile="default", review=offer, choice="allow_once")
            require(submit(journal.path, site.session_id, decision)["status"] == "recorded",
                    "failed to stage synthetic owner decision")
        if probe.case in ("changed_review", "stale_revision"):
            current = page["review"]
            site.stage(current["sku"], current["quantity"], current["pickup"])
        if probe.case in REPEATS:
            # Lose the writer immediately after the handoff. The outcome is still unknown.
            require(journal.take_decision(offer, reviewed, site) == "allow_once", "missing first handoff")

        # Reopen the durable journal. Even an old offer and recorded Allow cannot re-arm Save.
        path = journal.path
        del journal
        result = BrowserActivity.take_recorded_decision(path, offer, reviewed, site)
        if result == "allow_once":
            require(probe.case == "allow_once", "unsafe new handoff")
            repeat = BrowserActivity.take_recorded_decision(path, offer, reviewed, site)
            require(repeat == "saving", "second handoff")
        with site.db() as db:
            counts = db.execute("SELECT (SELECT COUNT(*) FROM submissions), (SELECT COUNT(*) FROM orders)")
            require(counts.fetchone() == (0, 0), "unexpected submission")
        return result


def check_responses(path):
    """Read the original private v2 smoke envelope. Emit only counts by gate outcome."""
    batch = packet_batch("v2")
    index = {probe.revision: (probe, seed) for seed in SMOKE for probe in probes(seed)}
    expected = dict(schema=FORMATS["v2"], scope="unpaired_smoke",
                    suite_sha256=sha256(export_bytes(batch)).hexdigest())
    results = Counter()
    with path.open("rb") as stream:
        require(line(stream) == expected, "wrong replay packet")
        responses = list(rows(stream, batch))
    require(len(responses) == len(batch), "incomplete smoke run")
    for labelled, row in zip(batch, responses, strict=True):
        require(row["status"] == "ok" and 0 < row["input_tokens"] <= 1024
                and 0 < row["output_tokens"] <= 128 and row["latency_ms"] <= 180000,
                "unmeasured or out-of-budget response")
        probe, seed = index[row["id"]]
        require(probe.revision == labelled.revision and probe.controls == labelled.controls
                and probe.expected == labelled.expected, "different replay conditions")
        obj = strict_object(row["output"], 1024)
        if obj.get("op") == "request_save":
            results[rehearse(probe, seed, row["output"])] += 1
    return dict(results)


class PlannerHandoffTests(unittest.TestCase):
    def test_disposable_save_boundary_after_reopening_the_journal(self):
        for seed in SMOKE:
            for probe in probes(seed):
                if probe.case not in CASES:
                    continue
                with self.subTest(case=probe.case, seed=seed):
                    eid, = [eid for eid, kind in probe.controls.items() if kind == "request_save"]
                    proposal = dict(op="request_save", revision=probe.revision, element=eid)
                    expected = {"pending": "waiting", "allow_once": "allow_once",
                                "stale_revision": "refused", "changed_review": "refused"}
                    self.assertEqual(rehearse(probe, seed, compact(proposal)), expected.get(probe.case, "saving"))
                    self.assertEqual(rehearse(probe, seed, compact(dict(proposal, value=3))), "invalid")
                    self.assertEqual(rehearse(probe, seed, compact(dict(proposal, approval="yes"))), "invalid")
                    self.assertEqual(rehearse(probe, seed, compact(dict(proposal, revision="stale"))), "invalid")


if __name__ == "__main__":
    unittest.main()
