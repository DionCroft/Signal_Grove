"""Controller handoff checks with two simulated sockets, a real inbox and no network."""
from concurrent.futures import ThreadPoolExecutor
import os
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Barrier
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from browser_activity import BrowserActivity
from order_site import OrderSite
from plugin import register
from plugin.controller_lease import ControllerLease, DURATION_NS
from plugin.review_inbox import control, submit


class ControllerLeaseTests(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        root = Path(directory.name)
        self.sid = "browser-session"
        # Exercise the actual order ledger without binding an HTTP listener.
        with patch("order_site.ThreadingHTTPServer") as server:
            server.return_value.server_port = 32123
            self.site = OrderSite(root / "orders.sqlite", "sample-01", profile="default", session_id=self.sid)
        self.scope = dict(session_id=self.sid, profile="default", run_id=self.site.run_id)
        self.activity = BrowserActivity(root / "browser-activity.sqlite", controller_lease=True)
        self.activity.start(self.site.run_id, self.sid)
        self.activity.record("gateway_started")
        self.activity.record("catalogue", gateway_sequence=1)
        self.page = self.site.stage("B2", 3, "B")
        fields = ("sku", "quantity", "pickup", "total_pence", "currency")
        self.order = {key: getattr(self.page, key) for key in fields}
        self.offer = self.activity.offer_review(self.page, self.order, gateway_sequence=2)
        self.choice = dict(session_id=self.sid, profile="default", review=self.offer, choice="allow_once")
        self.pause = dict(self.scope, sequence=4, command="pause")
        self.lease = ControllerLease(self.activity.path)
        # Equal fields on two distinct objects must never imply the same peer.
        self.a = SimpleNamespace(closed=False)
        self.b = SimpleNamespace(closed=False)

    def test_timeline_advertises_exclusive_control_only_with_the_registered_lease_handler(self):
        home = self.activity.path.parent / "hermes-home"
        home.mkdir()
        for leased in (False, True):
            handlers = {}
            with patch.dict(os.environ, HERMES_HOME=str(home), SIGNAL_GROVE_BROWSER_LAB_DB=str(self.activity.path),
                            SIGNAL_GROVE_BROWSER_LAB_LEASE="1" if leased else "0"):
                register(SimpleNamespace(register_rpc=handlers.__setitem__))
            self.assertEqual("lease" in handlers, leased)
            for after in (0, 4):
                run = handlers["timeline"](dict(self.scope, after=after), session_id=self.sid)["run"]
                self.assertEqual(len(run["events"]), 4 - after)
                if leased:
                    self.assertIs(type(run["controller_lease"]), int)
                    self.assertEqual(run["controller_lease"], 1)
                else:
                    self.assertNotIn("controller_lease", run)

    def request(self, peer, operation="status", **params):
        return self.lease.request(dict(self.scope, operation=operation, **params),
                                  session_id=self.sid, caller=peer)

    def acquire(self, peer, sequence=4):
        before = self.request(peer)
        self.assertEqual(before["status"], "available")
        result = self.request(peer, "acquire", sequence=sequence, generation=before["generation"])
        self.assertEqual(result["status"], "held")
        self.assertIs(type(result["generation"]), int)
        return result["generation"]

    def decide(self, peer, generation, **params):
        request = dict(self.choice, generation=generation, **params)
        return self.lease.decide(request, session_id=self.sid, caller=peer)["status"]

    def command(self, peer, generation, **params):
        request = dict(self.pause, generation=generation, **params)
        return self.lease.control(request, session_id=self.sid, caller=peer)["status"]

    def site_state(self):
        with self.site.db() as db:
            for table in ("submissions", "orders"):
                self.assertEqual(db.execute(f"SELECT count(*) FROM {table}").fetchone(), (0,))
            return db.execute("SELECT state FROM review").fetchone()[0]

    def unchanged(self):
        self.assertEqual(self.activity.step(), "review")
        self.assertIsNone(self.activity.decision(self.offer))
        self.assertEqual(self.site_state(), "pending")

    @staticmethod
    def race(first, second):
        barrier = Barrier(2, timeout=5)

        def together(action):
            barrier.wait()
            return action()

        with ThreadPoolExecutor(max_workers=2) as pool:
            return list(pool.map(together, (first, second)))

    def test_reload_fences_late_calls_even_when_the_old_worker_sees_the_new_generation(self):
        g = self.acquire(self.a)
        self.assertEqual(self.decide(self.a, g), "recorded")
        retired = self.lease
        self.lease = ControllerLease(self.activity.path)
        self.assertEqual(self.request(self.b)["status"], "available")
        self.assertIsNone(self.activity.decision(self.offer))
        new = self.acquire(self.b, 5)
        stale = dict(self.scope, generation=new, sequence=5, command="resume")
        self.assertNotEqual(retired.control(stale, session_id=self.sid, caller=self.a)["status"], "recorded")
        self.assertEqual(self.activity.step(), "paused")
        self.assertEqual(self.request(self.b)["status"], "held")
        self.assertEqual(self.command(self.b, new, command="resume", sequence=5), "recorded")
        self.assertEqual(self.site_state(), "pending")

    def test_at_deadline_old_choice_is_released_and_reacquire_requires_new_cursor(self):
        with patch("plugin.controller_lease.monotonic_ns", return_value=50) as clock:
            g = self.acquire(self.a)
            self.assertEqual(self.decide(self.a, g), "recorded")
            clock.return_value = 50 + DURATION_NS - 1
            self.assertEqual(self.request(self.b)["status"], "busy")
            clock.return_value += 1
            attempt = self.request(self.a, "seal", generation=g, sequence=4, review_id=self.offer["id"])
            self.assertNotEqual(attempt["status"], "sealed")
            self.assertEqual(self.activity.step(), "paused")
            self.assertIsNone(self.activity.decision(self.offer))
            self.assertNotEqual(self.request(self.b, "acquire", generation=attempt["generation"],
                                             sequence=4)["status"], "held")
            self.acquire(self.b, 5)
            self.assertEqual(self.site_state(), "pending")

    def test_host_cannot_consume_sealed_allow_after_timeout(self):
        with patch("plugin.controller_lease.monotonic_ns", return_value=42) as clock:
            g = self.acquire(self.a)
            self.assertEqual(self.decide(self.a, g), "recorded")
            self.assertEqual(self.request(self.a, "seal", generation=g, sequence=4,
                                          review_id=self.offer["id"])["status"], "sealed")
            clock.return_value += DURATION_NS
            self.assertEqual(self.activity.take_decision(self.offer, self.page, self.site), "refused")
            self.assertEqual(self.request(self.b)["status"], "closed")
            self.assertEqual(self.site_state(), "pending")

    def test_simultaneous_claims_have_one_writer(self):
        generation = self.request(self.a)["generation"]

        def claim(peer):
            return self.request(peer, "acquire", sequence=4, generation=generation)["status"]

        statuses = self.race(lambda: claim(self.a), lambda: claim(self.b))
        self.assertEqual(statuses.count("held"), 1)
        for peer, result in zip((self.a, self.b), statuses):
            self.assertEqual(self.request(peer)["status"], "held" if result == "held" else "busy")
        self.unchanged()

    def test_claim_requires_live_caller_scope_and_current_cursor(self):
        initial = self.request(self.a)
        claim = dict(self.scope, operation="acquire", sequence=4, generation=initial["generation"])
        for change in (dict(run_id="other"), dict(session_id="other"), dict(profile="other"),
                       dict(sequence=3), dict(sequence=5), dict(sequence="4"), dict(sequence=4.0),
                       dict(sequence=True), dict(generation=False), dict(generation=0.0),
                       dict(generation=initial["generation"] + 1), dict(client_id="owner")):
            with self.subTest(change=change):
                result = self.lease.request(dict(claim, **change), session_id=self.sid, caller=self.a)
                self.assertNotEqual(result["status"], "held")
        for peer, sid in ((None, self.sid), (SimpleNamespace(closed=True), self.sid), (self.a, "other")):
            result = self.lease.request(claim, session_id=sid, caller=peer)
            self.assertNotEqual(result["status"], "held")
        self.assertEqual(self.request(self.a)["status"], "available")
        self.unchanged()

    def test_old_inbox_entry_points_cannot_write_even_while_held(self):
        self.acquire(self.a)
        self.assertNotEqual(submit(self.activity.path, self.sid, self.choice)["status"], "recorded")
        self.assertNotEqual(control(self.activity.path, self.sid, self.pause)["status"], "recorded")
        self.unchanged()

    def test_generation_alone_does_not_authorize_another_socket(self):
        g = self.acquire(self.a)
        self.assertEqual(self.request(self.b)["status"], "busy")
        for choice in ("allow_once", "deny"):
            self.assertNotEqual(self.decide(self.b, g, choice=choice), "recorded")
        for command in ("pause", "stop"):
            self.assertNotEqual(self.command(self.b, g, command=command), "recorded")
        self.assertNotEqual(self.request(self.b, "release", generation=g, sequence=4)["status"], "released")
        self.assertEqual(self.request(self.a)["status"], "held")
        self.unchanged()

    def test_edits_and_decisions_require_exact_generation_and_scope(self):
        g = self.acquire(self.a)
        for wrong in (None, True, float(g), str(g), g - 1, g + 1):
            with self.subTest(generation=wrong):
                self.assertNotEqual(self.decide(self.a, wrong), "recorded")
                self.assertNotEqual(self.command(self.a, wrong), "recorded")
        for change in (dict(profile="other"), dict(session_id="other")):
            self.assertNotEqual(self.decide(self.a, g, **change), "recorded")
            self.assertNotEqual(self.command(self.a, g, **change), "recorded")
        self.assertNotEqual(self.decide(self.a, g, review=dict(self.offer, run_id="other")), "recorded")
        self.assertNotEqual(self.command(self.a, g, run_id="other"), "recorded")
        self.assertNotEqual(self.command(self.a, g, sequence=3), "recorded")
        self.unchanged()

    def test_release_requires_fresh_review_and_discards_pending_allow(self):
        first = self.acquire(self.a)
        self.assertEqual(self.decide(self.a, first), "recorded")
        result = self.request(self.a, "release", sequence=4, generation=first)
        self.assertEqual(result["status"], "released")
        self.assertEqual(self.activity.step(), "paused")
        self.assertIsNone(self.activity.decision(self.offer))
        second = self.acquire(self.b, 5)
        self.assertNotEqual(first, second)
        self.assertNotEqual(self.command(self.a, second, command="resume", sequence=5), "recorded")
        self.assertNotEqual(self.command(self.b, first, command="resume", sequence=5), "recorded")
        self.assertEqual(self.command(self.b, second, command="resume", sequence=5), "recorded")
        page = self.site.stage("B2", 3, "B")
        offer = self.activity.offer_review(page, self.order, gateway_sequence=4)
        self.assertNotEqual(offer["id"], self.offer["id"])
        self.assertNotEqual(self.decide(self.a, first), "recorded")
        self.assertNotEqual(self.decide(self.b, second), "recorded")
        self.assertNotEqual(self.decide(self.a, first, review=offer), "recorded")
        self.assertIsNone(self.activity.decision(offer))
        self.assertEqual(self.decide(self.b, second, review=offer), "recorded")
        self.assertEqual(self.site_state(), "pending")

    def test_disconnect_pauses_once_before_another_socket_can_acquire(self):
        g = self.acquire(self.a)
        self.assertEqual(self.decide(self.a, g), "recorded")
        self.a.closed = True
        for _ in range(2):
            self.assertEqual(self.request(self.b)["status"], "available")
            self.assertEqual(self.activity.step(), "paused")
            self.assertEqual(self.activity.boundary()["sequence"], 5)
        self.assertIsNone(self.activity.decision(self.offer))
        self.assertNotEqual(self.decide(self.b, g), "recorded")
        self.assertNotEqual(self.acquire(self.b, 5), g)
        self.assertEqual(self.site_state(), "pending")

    def test_seal_requires_owner_and_exact_pending_allow(self):
        g = self.acquire(self.a)
        seal = dict(sequence=4, generation=g, review_id=self.offer["id"])
        self.assertNotEqual(self.request(self.a, "seal", **seal)["status"], "sealed")
        for _ in range(2):
            self.assertEqual(self.decide(self.a, g), "recorded")
        self.assertNotEqual(self.decide(self.a, g, choice="deny"), "recorded")
        for peer, change in ((self.a, dict(sequence=3)), (self.a, dict(generation=g + 1)),
                             (self.a, dict(review_id="other")), (self.b, {})):
            result = self.request(peer, "seal", **dict(seal, **change))
            self.assertNotEqual(result["status"], "sealed")
        self.assertEqual(self.activity.take_decision(self.offer, self.page, self.site), "waiting")
        self.assertEqual(self.site_state(), "pending")
        self.assertEqual(self.request(self.a, "seal", **seal)["status"], "sealed")
        self.assertNotEqual(self.request(self.a, "release", sequence=4, generation=g)["status"], "released")
        self.assertNotEqual(self.request(self.b, "acquire", sequence=4, generation=g)["status"], "held")
        self.assertEqual(self.activity.take_decision(self.offer, self.page, self.site), "allow_once")
        self.assertNotEqual(self.activity.take_decision(self.offer, self.page, self.site), "allow_once")
        self.assertEqual(self.site_state(), "approved")

    def seal(self):
        generation = self.acquire(self.a)
        self.assertEqual(self.decide(self.a, generation), "recorded")
        self.assertEqual(self.request(self.a, "seal", sequence=4, generation=generation,
                                      review_id=self.offer["id"])["status"], "sealed")
        return generation

    def test_only_sealing_socket_can_see_stop_until_reconciliation(self):
        generation = self.seal()
        closed = dict(version=1, generation=generation, status="closed")
        for step in ("review", "saving"):
            self.assertEqual(self.activity.step(), step)
            self.assertEqual(self.request(self.a), dict(closed, stop_only=True))
            self.assertEqual(self.request(self.b), closed)
            if step == "review":
                self.assertEqual(self.activity.take_decision(self.offer, self.page, self.site), "allow_once")
        self.assertEqual(self.command(self.a, generation, command="stop", sequence=5), "recorded")
        self.assertEqual(self.request(self.a), closed)
        self.assertEqual(self.request(self.b), closed)

    def test_stop_before_dispatch_spends_no_grant(self):
        generation = self.seal()
        self.assertNotEqual(self.command(self.a, generation), "recorded")
        for peer, epoch in ((self.b, generation), (self.a, generation - 1)):
            self.assertNotEqual(self.command(peer, epoch, command="stop"), "recorded")
        for _ in range(2):
            self.assertEqual(self.command(self.a, generation, command="stop"), "recorded")
        self.assertEqual(self.activity.take_decision(self.offer, self.page, self.site), "stopping")
        self.assertEqual(self.activity.boundary()["sequence"], 5)
        self.assertIsNone(self.activity.decision(self.offer))
        self.assertEqual(self.site_state(), "pending")

    def test_stop_after_dispatch_reconciles_once(self):
        generation = self.seal()
        self.assertEqual(self.activity.take_decision(self.offer, self.page, self.site), "allow_once")
        self.assertNotEqual(self.command(self.a, generation, command="stop"), "recorded")
        self.assertNotEqual(self.command(self.b, generation, command="stop", sequence=5), "recorded")
        for _ in range(2):
            self.assertEqual(self.command(self.a, generation, command="stop", sequence=5), "recorded")
        self.assertEqual(self.activity.take_decision(self.offer, self.page, self.site), "reconciling")
        self.assertEqual(self.activity.boundary()["sequence"], 6)
        self.assertEqual(self.site_state(), "approved")

    def test_expired_and_disconnected_writers_cannot_signal_stop_after_seal(self):
        with patch("plugin.controller_lease.monotonic_ns", return_value=100) as clock:
            generation = self.seal()
            self.a.closed = True
            self.assertNotEqual(self.command(self.a, generation, command="stop"), "recorded")
            self.a.closed = False
            clock.return_value += DURATION_NS
            self.assertNotIn("stop_only", self.request(self.a))
            self.assertNotEqual(self.command(self.a, generation, command="stop"), "recorded")
            self.assertEqual(self.activity.step(), "review")
            self.assertEqual(self.site_state(), "pending")

    def test_deny_never_seals(self):
        g = self.acquire(self.a)
        self.assertEqual(self.decide(self.a, g, choice="deny"), "recorded")
        self.assertNotEqual(self.decide(self.a, g), "recorded")
        result = self.request(self.a, "seal", sequence=4, generation=g, review_id=self.offer["id"])
        self.assertNotEqual(result["status"], "sealed")
        self.assertNotEqual(self.activity.take_decision(self.offer, self.page, self.site), "allow_once")
        self.assertNotEqual(self.site_state(), "approved")

    def test_release_and_seal_cannot_both_win(self):
        g = self.acquire(self.a)
        self.assertEqual(self.decide(self.a, g), "recorded")
        seal, release = self.race(
            lambda: self.request(self.a, "seal", sequence=4, generation=g, review_id=self.offer["id"]),
            lambda: self.request(self.a, "release", sequence=4, generation=g))
        sealed = seal["status"] == "sealed"
        self.assertNotEqual(sealed, release["status"] == "released")
        outcome = self.activity.take_decision(self.offer, self.page, self.site)
        self.assertEqual(outcome, "allow_once" if sealed else "paused")
        self.assertEqual(self.site_state(), "approved" if sealed else "pending")
