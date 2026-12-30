"""Exercise the disposable review RPC in-process with synthetic pixels and an isolated journal."""
from base64 import b64decode, b64encode
from hashlib import sha256
from multiprocessing.shared_memory import SharedMemory
import json
import os
from pathlib import Path
from struct import pack
import sys
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import patch
from uuid import uuid4
import zlib

from audit_previews import audit, scan
from browser_activity import BrowserActivity
from order_site import OrderSite
from plugin import register
from plugin.preview import PreviewBuffer, read_preview


def png(*, width=480, height=192, fill=0, extra=b""):
    def chunk(kind, body):
        return pack(">I", len(body)) + kind + body + pack(">I", zlib.crc32(kind + body))

    header = pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    pixels = (b"\0" + bytes([fill]) * (3 * width)) * height + extra
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) + chunk(b"sRGB", b"\0")
            + chunk(b"IDAT", zlib.compress(pixels)) + chunk(b"IEND", b""))


class PreviewTests(unittest.TestCase):
    def setUp(self):
        folder = Path(self.enterContext(TemporaryDirectory(dir=SCRATCH)))
        home = folder / "hermes-home"
        home.mkdir()
        self.activity = BrowserActivity(folder / "browser-activity.sqlite")
        self.session = "lab-session"
        self.run_id = uuid4().hex
        self.activity.start(self.run_id, self.session)
        self.activity.record("gateway_started")
        self.activity.record("catalogue", gateway_sequence=1)
        self.order = dict(sku="B2", quantity=3, pickup="B", currency="GBP", total_pence=615)
        self.args = dict(session_id=self.session, run_id=self.run_id, profile="default", revision=1)
        expected = SimpleNamespace(**self.args, **self.order,
                                   destination="http://127.0.0.1:12345/lab/" + self.run_id + "/save")
        self.offer = self.activity.offer_review(expected, self.order, gateway_sequence=2)
        self.handlers = {}
        with patch.dict(os.environ, HERMES_HOME=str(home), SIGNAL_GROVE_BROWSER_LAB_DB=str(self.activity.path)):
            register(SimpleNamespace(register_rpc=self.handlers.__setitem__))
        self.buffer = PreviewBuffer()
        self.addCleanup(self.buffer.close)
        self.image = png(fill=91)

    def review(self, **changes):
        return self.handlers["review"]({**self.args, "preview": True, **changes}, session_id=self.session)

    def no_image(self, preview):
        # Never include image content in a failing test report.
        self.assertTrue(preview is None, "An unavailable preview was returned")

    def test_opt_in_returns_exact_envelope_without_changing_review_or_journal(self):
        self.assertTrue(self.buffer.publish(self.offer, 4, self.image))
        for args in (self.args, dict(self.args, preview=False)):
            plain = self.handlers["review"](args, session_id=self.session)
            self.assertEqual(set(plain), {"version", "server_ms", "review"})
            self.assertTrue(plain["review"] == self.offer)
        response = self.review()
        self.assertTrue(response["review"] == self.offer)
        preview = response["preview"]
        self.assertIsNotNone(preview)
        encoded = preview.pop("data")
        self.assertTrue(b64decode(encoded, validate=True) == self.image)
        self.assertTrue(preview == dict(version=1, review_id=self.offer["id"], run_id=self.run_id,
                                        session_id=self.session, profile="default", revision=1, sequence=4,
                                        mime="image/png", width=480, height=192,
                                        sha256=sha256(self.image).hexdigest()))
        self.assertTrue(self.review()["preview"]["data"] == encoded)
        timeline = self.handlers["timeline"](dict(session_id=self.session, profile="default",
                                                  run_id=self.run_id, after=0), session_id=self.session)
        self.assertFalse(encoded in str(timeline))
        self.assertFalse(self.image in self.activity.path.read_bytes())
        self.assertFalse(b64encode(self.image) in self.activity.path.read_bytes())

    def test_missing_corrupt_or_closed_image_leaves_review_available(self):
        self.no_image(self.review()["preview"])
        self.buffer.publish(self.offer, 4, self.image)
        segment = SharedMemory(name="sg_preview_" + self.offer["id"], track=False)
        try:
            location = bytes(segment.buf).find(self.image)
            self.assertGreater(location, 0)
            segment.buf[location - 1] ^= 1  # A valid PNG with the wrong digest.
            result = self.review()
            self.no_image(result["preview"])
            self.assertTrue(result["review"] == self.offer)
            self.buffer.close()
            self.buffer.close()
            self.assertFalse(any(segment.buf))
        finally:
            segment.close()
        self.no_image(self.review()["preview"])
        self.assertTrue(self.review()["review"] == self.offer)
        with self.assertRaises(ValueError):
            self.buffer.publish(self.offer, 4, self.image)

    def test_exact_opt_in_and_authorized_context_only(self):
        self.buffer.publish(self.offer, 4, self.image)
        for value in ("true", 1, 0, None, [], {}):
            with self.assertRaises(ValueError):
                self.review(preview=value)
        for changes in (dict(session_id="other"), dict(profile="other"), dict(extra=True), dict(revision=True)):
            with self.assertRaises(ValueError):
                self.review(**changes)
        for changes in (dict(run_id="other"), dict(revision=2)):
            response = self.review(**changes)
            self.assertIsNone(response["review"])
            self.no_image(response["preview"])
        for changes in (dict(session_id="other"), dict(run_id=uuid4().hex), dict(profile="other"),
                        dict(id="../invalid"), dict(revision=2), dict(order=dict(self.order, pickup="A")),
                        dict(expires_ms=self.offer["expires_ms"] + 1)):
            self.no_image(read_preview(dict(self.offer, **changes), 4))
        self.no_image(read_preview(self.offer, 3))
        self.activity.record("saving")
        self.no_image(self.review()["preview"])

    def test_closed_review_is_not_offered_even_before_expiry(self):
        self.buffer.publish(self.offer, 4, self.image)
        self.activity.record("denied")
        with patch("plugin.now_ms", return_value=self.offer["expires_ms"] - 1):
            for extra in ({}, {"preview": False}, {"preview": True}):
                with self.subTest(extra=extra):
                    result = self.handlers["review"]({**self.args, **extra}, session_id=self.session)
                    self.assertTrue(result["review"] is None, "closed review was returned")
                    self.no_image(result.get("preview"))
        for choice in ("allow_once", "deny"):
            params = dict(session_id=self.session, profile="default", review=self.offer, choice=choice)
            self.assertEqual(self.handlers["decide"](params, session_id=self.session)["status"], "changed")
        self.assertIsNone(self.activity.decision(self.offer))

    def test_new_observation_hides_unconsumed_older_offer(self):
        self.activity.record("review", revision=2, order=self.order, gateway_sequence=3)
        self.assertIsNone(self.review()["review"])
        self.assertIsNone(self.handlers["review"](self.args, session_id=self.session)["review"])

        params = dict(session_id=self.session, profile="default", review=self.offer, choice="allow_once")
        self.assertEqual(self.handlers["decide"](params, session_id=self.session)["status"], "changed")
        self.assertIsNone(self.activity.decision(self.offer))

    def test_changed_fields_cannot_reopen_the_same_revision(self):
        self.activity.record("review", revision=1, order=dict(self.order, pickup="A"), gateway_sequence=3)
        self.assertIsNone(self.review()["review"])
        params = dict(session_id=self.session, profile="default", review=self.offer, choice="allow_once")
        self.assertEqual(self.handlers["decide"](params, session_id=self.session)["status"], "changed")
        self.assertIsNone(self.activity.decision(self.offer))

    def test_wrong_profile_alone_does_not_close_the_owner_review(self):
        params = dict(session_id=self.session, profile="other", review=self.offer, choice="allow_once")
        decide = self.handlers["decide"]
        self.assertEqual(decide(params, session_id=self.session)["status"], "invalid")
        self.assertTrue(self.review()["review"] == self.offer)
        params["profile"] = "default"
        self.assertEqual(decide(params, session_id=self.session)["status"], "recorded")
        self.assertIsNone(self.review()["review"])

    def test_no_preview_at_expiry_or_when_expiring_during_copy(self):
        self.buffer.publish(self.offer, 4, self.image)
        expiry = self.offer["expires_ms"]
        for times in ([expiry], [expiry - 1, expiry]):
            with patch("plugin.now_ms", side_effect=times):
                response = self.review()
            self.no_image(response["preview"])
            self.assertIsNone(response["review"])

    def test_pause_removes_preview_even_before_the_writer_closes(self):
        self.buffer.publish(self.offer, 4, self.image)
        result = self.handlers["control"](dict(session_id=self.session, profile="default", run_id=self.run_id,
                                               command="pause", sequence=4), session_id=self.session)
        self.assertEqual(result["status"], "recorded")
        self.no_image(self.review()["preview"])

    def test_preview_never_enters_a_decision(self):
        self.buffer.publish(self.offer, 4, self.image)
        decision = dict(session_id=self.session, profile="default", review=self.offer, choice="deny")
        decide = self.handlers["decide"]
        self.assertEqual(decide(dict(decision, preview=True), session_id=self.session)["status"], "invalid")
        self.assertEqual(decide(decision, session_id=self.session)["status"], "recorded")
        self.no_image(self.review()["preview"])
        self.assertFalse(b64encode(self.image) in self.activity.path.read_bytes())

    def test_invalid_binding_size_dimensions_or_png_structure_never_publish(self):
        for image in (b"", b"x" * 24_577, png(width=479), png(height=191), png(extra=b"x"),
                      self.image[:-1], self.image + b"x", self.image[:-1] + b"x"):
            with self.assertRaises(ValueError):
                self.buffer.publish(self.offer, 4, image)
        for invalid in ("A" * 32, "a" * 31, "a" * 33, "bad/name", None):
            with self.assertRaises(ValueError):
                self.buffer.publish(dict(self.offer, id=invalid), 4, self.image)
        for sequence in (False, 4.0, "4", -1, 0, 33):
            with self.assertRaises(ValueError):
                self.buffer.publish(self.offer, sequence, self.image)
        self.no_image(self.review()["preview"])


class EvidenceTests(unittest.TestCase):
    def setUp(self):
        self.folder = Path(self.enterContext(TemporaryDirectory(dir=SCRATCH)))
        (self.folder / "hermes-home").mkdir()
        for name in ("browser.log", "gateway.log", "hermes-home/state.db"):
            (self.folder / name).touch()

    def completed(self):
        site = OrderSite(self.folder / "orders.sqlite", "sample-01", profile="default")
        self.addCleanup(site.server.server_close)
        review = site.stage("B2", 3, "B")
        journal = BrowserActivity(self.folder / "browser-activity.sqlite")
        journal.start(site.run_id, site.session_id)
        journal.record("gateway_started")
        journal.record("catalogue", gateway_sequence=1)
        order = dict(sku="B2", quantity=3, pickup="B", currency="GBP", total_pence=615)
        journal.offer_review(review, order, gateway_sequence=2)
        self.assertTrue(site.decide(review, "allow_once", profile=site.profile, session_id=site.session_id))
        journal.record("saving")
        self.assertEqual(site._save(review.action_id, str(review.revision)), "committed")
        journal.record("saved", gateway_sequence=3)
        journal.record("verified", gateway_sequence=4, order=order)
        evidence = dict(case="allow_once", seed=site.seed, prompt_count=1, reply_count=1,
                        original_admission_recovered=True, browser_activity_events=7, review_count=1,
                        committed_records=1, submit_attempts=1, observed_save_count=1,
                        observed_browser_submission_count=1, receipt_match=True, browser_readback_match=True,
                        reply_matches_receipt=True, preview=dict(crops_checked=1, overlay_withheld=False, released=True))
        (self.folder / "evidence.json").write_text(json.dumps(evidence), encoding="utf8")
        self.assertEqual(audit([self.folder])["orders"], 1)
        return site

    def test_no_signature_can_cross_a_scan_boundary(self):
        log = self.folder / "gateway.log"
        for marker in (png(), b64encode(png())):
            log.write_bytes(b"x" * 65532 + marker)
            with self.assertRaisesRegex(AssertionError, "PNG signature"):
                scan(log)

    def test_duplicate_run_or_submit_cannot_inflate_the_report(self):
        site = self.completed()
        with self.assertRaisesRegex(AssertionError, "repeated lab trial"):
            audit([self.folder, self.folder])
        with site.db(write=True) as db:
            db.execute("INSERT INTO submissions(run_id,outcome) SELECT run_id,outcome FROM submissions")
        with self.assertRaisesRegex(AssertionError, "unexpected order effect"):
            audit([self.folder])

    def test_changed_order_and_mislabeled_outcome_are_refused(self):
        site = self.completed()
        path = self.folder / "evidence.json"
        raw = path.read_bytes()
        path.write_text(json.dumps(dict(json.loads(raw), case="deny")), encoding="utf8")
        with self.assertRaisesRegex(AssertionError, "unexpected terminal step"):
            audit([self.folder])
        path.write_bytes(raw)
        with site.db(write=True) as db:
            body = json.loads(db.execute("SELECT body FROM orders").fetchone()[0])
            db.execute("UPDATE orders SET body = ?", (json.dumps(dict(body, pickup="A")),))
        with self.assertRaisesRegex(AssertionError, "review differs"):
            audit([self.folder])


if __name__ == "__main__":
    if len(sys.argv) != 2 or not Path(sys.argv[1]).is_dir():
        raise SystemExit("Pass an existing scratch directory")
    SCRATCH = Path(sys.argv.pop(1)).resolve()
    if sys.platform == "win32" and SCRATCH.drive.upper() != "E:":
        raise SystemExit("Windows scratch must be on E:")
    unittest.main(verbosity=2)
