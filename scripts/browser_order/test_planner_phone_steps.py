"""One-use proposal checks on the real activity schema without a browser or gateway."""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Barrier
import unittest
from unittest.mock import patch

from browser_activity import BrowserActivity
from plugin.controller_lease import create_controller
from plugin.phone_steps import submit, take
from plugin.review_inbox import canonical, transaction


def catalogue():
    return dict(revision="r000000000001", rows=[
        dict(id=f"e{i:06x}", sku=sku, description=colour + " notebook", stock=stock,
             unit_pence=unit, shipping_pence=shipping)
        for i, (sku, colour, stock, unit, shipping) in enumerate([
            ("B1", "Blue", 8, 175, 125), ("B2", "Blue", 3, 205, 0),
            ("B3", "Blue", 2, 100, 0), ("G1", "Green", 8, 95, 0)])])


def form(revision=2, quantity=None, pickup=None):
    return dict(revision=f"r{revision:012x}", sku="B2", quantity=quantity, pickup=pickup,
                controls=["e000004", "e000005", "e000006"])


class PhoneStepTests(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name).resolve() / "browser-activity.sqlite"
        self.activity = BrowserActivity(self.path, phone_steps=True)
        self.scope = dict(run_id="a" * 32, session_id="synthetic", profile="default")
        self.activity.start(self.scope["run_id"], self.scope["session_id"])
        self.activity.record("gateway_started")
        self.page("catalogue", catalogue())
        self.select = dict(op="choose", revision=catalogue()["revision"], element="e000001")

    def page(self, kind, page):
        self.activity.record(kind, gateway_sequence=self.activity.boundary()["sequence"] + 1, page=page)
        self.sequence = self.activity.boundary()["sequence"]

    def request(self, proposal):
        return dict(self.scope, sequence=self.sequence, proposal=proposal)

    def send(self, proposal):
        return submit(self.path, self.scope["session_id"], self.request(proposal))["status"]

    def test_four_steps_leave_timeline_and_approval_untouched(self):
        def check(proposal):
            before = self.activity.boundary()
            self.assertIsNone(take(self.path, self.sequence))
            self.assertEqual(self.send(proposal), "recorded")
            self.assertEqual(self.send(proposal), "refused")
            self.assertEqual(take(self.path, self.sequence), canonical(proposal))
            self.assertEqual(self.send(proposal), "refused")
            with self.assertRaises(ValueError):
                take(self.path, self.sequence)
            self.assertEqual(self.activity.boundary(), before)

        check(self.select)
        self.page("item_selected", form())
        check(dict(revision=form()["revision"], op="fill", element="e000004", value=3))
        self.page("quantity_entered", form(3, 3))
        check(dict(revision=form(3)["revision"], op="choose", element="e000005"))
        self.page("pickup_selected", form(4, 3, "B"))
        check(dict(revision=form(4)["revision"], op="request_review", element="e000006"))
        with transaction(self.path) as db:
            self.assertEqual(db.execute("SELECT count(*) FROM event").fetchone(), (6,))
            self.assertEqual(db.execute("SELECT count(*) FROM review").fetchone(), (0,))
            self.assertEqual(db.execute("SELECT count(*) FROM phone_steps WHERE consumed = 1").fetchone(), (4,))

    def test_scope_and_types(self):
        request = self.request(self.select)
        for params in (None, [], {}, dict(request, session_id="other"), dict(request, run_id="b" * 32),
                       dict(request, profile="other"), dict(request, extra=True),
                       dict(request, sequence=3.0), dict(request, sequence=True), dict(request, sequence=2)):
            self.assertEqual(submit(self.path, "synthetic", params), {"status": "refused"})
        self.assertEqual(submit(self.path, "other", request), {"status": "refused"})
        self.assertEqual(submit(self.path, "other", dict(request, session_id="other")), {"status": "refused"})
        self.assertIsNone(take(self.path, self.sequence))

    def test_only_known_row_ids_and_exact_revisions(self):
        for proposal in (None, [], {}, dict(self.select, op="request_save"), dict(self.select, value=3),
                         dict(self.select, revision="r000000000000"), dict(self.select, element="e000099")):
            self.assertEqual(self.send(proposal), "refused")
        self.assertEqual(self.send(self.select), "recorded")
        self.assertEqual(self.send(dict(self.select, element="e000000")), "refused")
        self.assertEqual(take(self.path, self.sequence), canonical(self.select))

    def test_form_actions_match_the_exact_control_and_integer(self):
        self.page("item_selected", form())
        fill = dict(revision=form()["revision"], op="fill", element="e000004", value=3)
        for bad in (True, "3", 3.0, 2, None):
            self.assertEqual(self.send(dict(fill, value=bad)), "refused")
        self.assertEqual(self.send(dict(fill, element="e000005")), "refused")
        self.page("quantity_entered", form(3, 3))
        self.assertEqual(self.send(dict(fill, revision=form(3)["revision"])), "refused")
        choice = dict(revision=form(3)["revision"], op="choose", element="e000005")
        self.assertEqual(self.send(dict(choice, value="B")), "refused")
        self.assertEqual(self.send(dict(choice, element="e000006")), "refused")
        self.page("pickup_selected", form(4, 3, "B"))
        review = dict(revision=form(4)["revision"], op="request_review", element="e000006")
        for op in ("allow_once", "save", "request_save", "choose"):
            self.assertEqual(self.send(dict(review, op=op)), "refused")

    def test_malformed_pages_are_unavailable(self):
        rows = catalogue()["rows"]
        for invalid in (rows[:3], [rows[0], *rows[:3]], [dict(rows[0], id=rows[1]["id"]), *rows[1:]],
                        [dict(rows[0], stock=True), *rows[1:]], [dict(rows[0], shipping_pence=-1), *rows[1:]],
                        [dict(rows[0], note="unknown"), *rows[1:]]):
            self.page("catalogue", dict(catalogue(), rows=invalid))
            self.assertEqual(self.send(self.select), "refused")
        for page in (dict(form(), controls=["e000004"] * 3), form(2, 2), form(2, 3), form(2, None, "A"),
                     dict(form(), extra=True), dict(form(), revision="r000000000002\n")):
            self.page("item_selected", page)
            action = dict(revision=page["revision"], op="fill", element="e000004", value=3)
            self.assertEqual(self.send(action), "refused")
        self.page("pickup_selected", form(4, 3.0, "B"))
        self.assertEqual(self.send(dict(revision=form(4)["revision"], op="request_review", element="e000006")),
                         "refused")

    def test_age_limits_are_checked_at_both_boundaries(self):
        start = self.activity.boundary()["at_ms"]
        for age in (-1, 25_000):
            with patch("plugin.phone_steps.now_ms", return_value=start + age):
                self.assertEqual(self.send(self.select), "refused")
        with patch("plugin.phone_steps.now_ms", return_value=start + 24_999):
            self.assertEqual(self.send(self.select), "recorded")
        with patch("plugin.phone_steps.now_ms", return_value=start + 25_000), self.assertRaises(ValueError):
            take(self.path, self.sequence)

    def test_superseded_and_post_review_events(self):
        self.assertEqual(self.send(self.select), "recorded")
        previous = self.sequence
        self.page("review", catalogue())
        with self.assertRaises(ValueError):
            take(self.path, previous)
        self.assertEqual(self.send(self.select), "refused")
        self.page("verified", catalogue())
        self.assertEqual(self.send(self.select), "refused")

    def test_changed_observation_or_rebound_session_invalidates_handoff(self):
        self.assertEqual(self.send(self.select), "recorded")
        event = self.activity.boundary()
        with transaction(self.path, write=True) as db:
            db.execute("UPDATE event SET body=? WHERE sequence=?",
                       (canonical(dict(event, gateway_sequence=91)), self.sequence))
        with self.assertRaises(ValueError):
            take(self.path, self.sequence)
        with transaction(self.path, write=True) as db:
            db.execute("UPDATE event SET body=? WHERE sequence=?", (canonical(event), self.sequence))
            db.execute("UPDATE run SET session_id='other'")
        with self.assertRaises(ValueError):
            take(self.path, self.sequence)

    def test_ordinary_activity_does_not_enable_planning(self):
        activity = BrowserActivity(self.path.parent / "plain.sqlite")
        activity.start(self.scope["run_id"], self.scope["session_id"])
        activity.record("gateway_started")
        activity.record("catalogue", gateway_sequence=3, page=catalogue())
        self.assertEqual(submit(activity.path, "synthetic", self.request(self.select)), {"status": "refused"})
        with self.assertRaises(ValueError):
            take(activity.path, self.sequence)

    def test_new_sequence_cannot_reuse_a_consumed_revision(self):
        self.assertEqual(self.send(self.select), "recorded")
        self.assertEqual(take(self.path, self.sequence), canonical(self.select))
        self.page("item_selected", form(1))
        self.assertEqual(self.send(dict(revision=form(1)["revision"], op="fill", element="e000004", value=3)),
                         "refused")
        with self.assertRaises(ValueError):
            take(self.path, self.sequence)

    def test_leased_run_cannot_use_proposals(self):
        with transaction(self.path, write=True) as db:
            create_controller(db)
        self.assertEqual(self.send(self.select), "refused")
        with self.assertRaises(ValueError):
            take(self.path, self.sequence)

    def test_racing_writers_and_consumers(self):
        barrier = Barrier(2, timeout=5)

        def write(action):
            barrier.wait()
            return self.send(action)

        def read(_):
            barrier.wait()
            try:
                return take(self.path, self.sequence)
            except ValueError:
                return "already taken"

        attempts = [self.select, dict(self.select, element="e000000")]
        with ThreadPoolExecutor(max_workers=2) as pool:
            result = list(pool.map(write, attempts))
            self.assertCountEqual(result, ["recorded", "refused"])
            expected = canonical(attempts[result.index("recorded")])
            self.assertCountEqual(pool.map(read, range(2)), [expected, "already taken"])


if __name__ == "__main__":
    unittest.main()
