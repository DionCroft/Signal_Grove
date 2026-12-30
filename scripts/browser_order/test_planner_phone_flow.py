"""Single-session preparation, independent host checks and closed-journal reconciliation."""
from copy import deepcopy
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from types import SimpleNamespace
from unittest.mock import Mock, patch

from audit_phone_steps import check_result, check_steps
from browser_activity import BrowserActivity
from guarded_form import FormGate
from order_site import Review, catalogue
from phone_planner import PhonePlanner, STAGES
from planner_selection import question, resolve
from plugin.phone_steps import submit
from plugin.review_inbox import control, submit as decide, transaction


class PhoneFlow(unittest.TestCase):
    def setUp(self):
        scratch = TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.path = Path(scratch.name).resolve() / "activity.sqlite"
        self.activity = BrowserActivity(self.path, phone_steps=True)
        self.identity = ("d" * 32, "demo")
        self.activity.start(*self.identity)
        self.activity.record("gateway_started")
        self.planner = PhonePlanner(self.activity)
        self.items = catalogue("sample-01")
        self.inputs = (self.items, ["quantity", "pickup"], "a" * 64)
        self.probe = question(*self.inputs)
        self.order = dict(sku="B2", quantity=3, pickup="B", total_pence=615, currency="GBP")

    def send(self, index=1):
        event = self.activity.boundary()
        page = event["page"]
        i = event["sequence"] - 3
        identifier = page["rows"][index]["id"] if not i else page["controls"][i - 1]
        action = dict(op=("choose", "fill", "choose", "request_review")[i],
                      revision=page["revision"], element=identifier)
        if i == 1:
            action["value"] = 3
        args = dict(session_id="demo", run_id=self.identity[0], profile="default",
                    sequence=event["sequence"], proposal=action)
        self.assertEqual(submit(self.path, "demo", args), {"status": "recorded"})

    def complete(self, *, review=True):
        with patch("phone_planner.sleep", side_effect=lambda _: self.send()):
            winner = resolve(*self.inputs, self.planner.catalogue(self.probe, 10))
            gate = FormGate(self.items, winner)
            for i, stage in enumerate(STAGES[1:]):
                state = gate.expected()
                offer = gate.issue(state)
                raw = self.planner.form_page(offer, state["sku"], stage, 20 + i)
                self.assertEqual(gate.accept(offer, raw, state), ("quantity", "pickup", "review")[i])
        if not review:
            return
        self.activity.record("review", gateway_sequence=30, revision=1, order=self.order)
        with transaction(self.path) as db:
            self.events = [json.loads(row[0]) for row in db.execute("SELECT body FROM event ORDER BY sequence")]
            self.rows = db.execute("SELECT sequence,run_id,session_id,revision,observation,proposal,consumed "
                                   "FROM phone_steps ORDER BY sequence").fetchall()

    def prepare_edit(self):
        self.complete(review=False)
        scope = dict(run_id=self.identity[0], session_id=self.identity[1], profile="default")
        self.site = SimpleNamespace(**scope, catalogue=self.items, decide=Mock(return_value=True))
        address = "https://lab.invalid/lab/" + self.identity[0] + "/save"
        first = Review(**scope, action_id="first", revision=1, destination=address, **self.order)
        self.prior = self.activity.offer_review(first, self.order, gateway_sequence=30)
        self.owner = dict(session_id="demo", profile="default", choice="allow_once")
        # Even an Allow waiting at the first review cannot travel with a correction.
        self.assertEqual(decide(self.path, "demo", dict(self.owner, review=self.prior))["status"], "recorded")
        self.assertEqual(control(self.path, "demo", dict(scope, command="pause", sequence=7))["status"], "recorded")
        self.assertEqual(control(self.path, "demo", dict(scope, command="resume_pickup_a", sequence=8,
                                                        revision=1))["status"], "recorded")
        edited = dict(self.order, pickup="A")
        self.revised = Review(**scope, action_id="second", revision=2, destination=address, **edited)
        self.fresh = self.activity.offer_review(self.revised, edited, gateway_sequence=31)
        self.assertNotEqual(self.prior["id"], self.fresh["id"])

    def take_edit(self, prior):
        return self.activity.take_decision(self.fresh, self.revised, self.site, prior_phone_review=prior)

    def test_explicit_edit_requires_distinct_allow_and_is_consumed_once(self):
        self.prepare_edit()
        self.assertEqual(decide(self.path, "demo", dict(self.owner, review=self.prior))["status"], "changed")
        self.assertEqual(self.take_edit(self.prior), "waiting")
        self.site.decide.assert_not_called()
        self.assertEqual(decide(self.path, "demo", dict(self.owner, review=self.fresh))["status"], "recorded")
        for prior in (None, {}, dict(self.prior, revision=True), dict(self.prior, session_id="other"),
                      dict(self.prior, id=self.fresh["id"]), dict(self.prior, destination="other"),
                      dict(self.prior, order=dict(self.order, total_pence=610))):
            self.assertEqual(self.take_edit(prior), "refused")
        self.site.decide.assert_not_called()
        self.assertEqual(self.take_edit(self.prior), "allow_once")
        self.assertEqual(self.take_edit(self.prior), "saving")
        self.site.decide.assert_called_once()
        self.assertEqual(self.site.decide.call_args.args, (self.revised, "allow_once"))

    def test_phone_edit_needs_the_exact_consumed_pages_and_paused_control(self):
        self.prepare_edit()
        self.assertEqual(decide(self.path, "demo", dict(self.owner, review=self.fresh))["status"], "recorded")
        with transaction(self.path, write=True) as db:
            db.execute("UPDATE phone_steps SET consumed=0 WHERE sequence=6")
        self.assertEqual(self.take_edit(self.prior), "refused")
        with transaction(self.path, write=True) as db:
            db.execute("UPDATE phone_steps SET consumed=1 WHERE sequence=6")
            original = db.execute("SELECT body FROM event WHERE sequence=9").fetchone()[0]
        for fields in (dict(pickup=None), dict(revision=True), dict(pickup="B"), dict(kind="stopping")):
            with transaction(self.path, write=True) as db:
                db.execute("UPDATE event SET body=? WHERE sequence=9", (json.dumps(dict(json.loads(original), **fields)),))
            self.assertEqual(self.take_edit(self.prior), "refused")
        self.site.decide.assert_not_called()

    def test_readback_must_show_the_same_saved_total_on_the_reviewed_site(self):
        origin = "http://127.0.0.1:8080/lab/" + self.identity[0]
        final = dict(reference="ORDER-123456ABCDEF", order=self.order)
        data = dict(success=True, exit_code=0, workspace="fixture",
                    output=f"new_tab: {'C'*32} {origin}/receipt\norder_receipt: {final['reference']} 615\n")

        def check(result):
            text = ('<untrusted_tool_result source="browser_exec">\nfixture\n\n'
                    + json.dumps(result) + '\n</untrusted_tool_result>')
            check_result("readback", text, origin + "/save", final)

        check(data)
        for changes in (dict(success=False), dict(exit_code=False),
                        *(dict(output=data["output"].replace(a, b)) for a, b in
                          (("8080", "8081"), ("615", "515"), ("ABCDEF", "ABCDFE"), ("/receipt", "")))):
            with self.subTest(changes=changes), self.assertRaises(AssertionError):
                check({**data, **changes})

    def test_four_checked_proposals_cannot_approve(self):
        self.complete()
        summary = self.planner.evidence(dict(events=self.events, phone_steps=1))
        self.assertEqual(summary["proposals"], 4)
        check_steps(self.events, self.rows, self.identity, self.items, 1)
        with transaction(self.path) as db:
            self.assertEqual(db.execute("SELECT count(*) FROM review").fetchone(), (0,))
        with self.assertRaises(AssertionError):
            self.planner.catalogue(self.probe, 31)

    def test_cheaper_wrong_colour_does_not_fall_back(self):
        with patch("phone_planner.sleep", side_effect=lambda _: self.send(index=3)):
            result = self.planner.catalogue(self.probe, 10)
        with self.assertRaises(ValueError):
            resolve(*self.inputs, result)
        self.assertEqual(self.activity.step(), "catalogue")

    def test_timeout_does_not_manufacture_a_choice(self):
        with patch("phone_planner.monotonic", side_effect=(0.0, 25.0)), self.assertRaises(TimeoutError):
            self.planner.catalogue(self.probe, 10)
        with transaction(self.path) as db:
            self.assertEqual(db.execute("SELECT count(*) FROM phone_steps").fetchone(), (0,))

    def test_replay_must_match_consumed_rows_and_confirmed_fields(self):
        self.complete()
        for name in ("session_id", "revision", "observation", "proposal", "consumed"):
            altered = list(self.rows)
            row = list(altered[1])
            row[("sequence", "run_id", "session_id", "revision", "observation", "proposal", "consumed").index(name)] = (
                0 if name == "consumed" else "{}")
            altered[1] = tuple(row)
            with self.subTest(field=name), self.assertRaises(AssertionError):
                check_steps(self.events, altered, self.identity, self.items, 1)
        events = deepcopy(self.events)
        events[-1]["order"]["total_pence"] += 1
        with self.assertRaises(AssertionError):
            check_steps(events, self.rows, self.identity, self.items, 1)
        with self.assertRaises(AssertionError):
            check_steps(self.events, self.rows, self.identity, self.items, 0)


if __name__ == "__main__":
    unittest.main()
