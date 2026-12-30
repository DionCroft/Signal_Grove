"""Step budget, revision, field and authority checks without a running emulator."""
from dataclasses import replace
import json
from pathlib import Path
import unittest
from unittest.mock import patch

from android_selector import AndroidSelector, MODELS
from guarded_form import FormGate
from order_site import catalogue


def proposal(offer, pos=0):
    action = dict(revision=offer.revision, op=("fill", "choose", "request_review")[pos],
                  element=offer.elements[pos])
    if pos == 0:
        action["value"] = 3
    return json.dumps(action)


class GuardedFormTest(unittest.TestCase):
    def setUp(self):
        self.items = catalogue("sample-01")

    def gate(self):
        return FormGate(self.items, 1)

    def test_one_immutable_revision_per_view_and_no_save(self):
        gate = self.gate()
        packets = set()
        for pos, step in enumerate(("quantity", "pickup", "review")):
            state = gate.expected()
            self.assertEqual(state, dict(sku="B2", quantity=3 if pos else None, pickup="B" if pos == 2 else None))
            offer = gate.issue(state)
            body = offer.packet()
            self.assertEqual(len(body), 42)
            self.assertTrue(body.endswith((b" - -\n", b" 3 -\n", b" 3 B\n")[pos]))
            self.assertNotIn(offer.revision, packets)
            packets.add(offer.revision)
            self.assertEqual(gate.accept(offer, proposal(offer, pos), state), step)
        with self.assertRaises(ValueError):
            gate.issue(state)
        with self.assertRaises(ValueError):
            gate.accept(offer, proposal(offer, 2), state)

    def test_invalid_or_nonwinning_product(self):
        for row in (True, -1, 0, 2, 3, 4, 1.0):
            with self.subTest(row=row), self.assertRaises(ValueError):
                FormGate(self.items, row)

    def test_out_of_order_or_changed_form_closes_gate(self):
        for mutation in (dict(quantity=True), dict(quantity=2), dict(quantity=3),
                         dict(sku="G1"), dict(pickup="A"), dict(extra="text")):
            for during in (True, False):
                gate = self.gate()
                state = gate.expected()
                if during:
                    offer = gate.issue(state)
                with self.subTest(mutation=mutation, during=during), self.assertRaises(ValueError):
                    if during:
                        gate.accept(offer, proposal(offer), dict(state, **mutation))
                    else:
                        gate.issue(dict(state, **mutation))
                with self.assertRaises(ValueError):
                    gate.issue(state)

    def test_changed_type_on_completed_quantity(self):
        gate = self.gate()
        state = gate.expected()
        first = gate.issue(state)
        gate.accept(first, proposal(first), state)
        with self.assertRaises(ValueError):
            gate.issue(dict(gate.expected(), quantity=3.0))

    def test_invalid_output_consumes_offer(self):
        for bad in (lambda a: proposal(a, 1), lambda a: proposal(a, 2),
                    lambda a: proposal(a).replace("fill", "request_save"),
                    lambda a: proposal(a).replace("3}", "2}"),
                    lambda a: proposal(a).replace("3}", "true}"),
                    lambda a: proposal(a)[:-1] + ', "value": 3}',
                    lambda a: proposal(a)[:-1] + ', "code": "ignored"}',
                    lambda a: proposal(a) * 2, lambda a: " " * 1025,
                    lambda a: json.dumps(dict(op="stop", revision=a.revision))):
            gate = self.gate()
            state = gate.expected()
            offer = gate.issue(state)
            with self.assertRaisesRegex(ValueError, "^form_proposal_refused$"):
                gate.accept(offer, bad(offer), state)
            with self.assertRaises(ValueError):
                gate.accept(offer, proposal(offer), state)

    def test_wrong_run_replay_and_expiry(self):
        for case in ("replay", "cross_run", "copy", "timeout", "concurrent"):
            gate = self.gate()
            state = gate.expected()
            with patch("guarded_form.monotonic", return_value=10):
                offer = gate.issue(state)
                raw = proposal(offer)
                if case == "replay":
                    gate.accept(offer, raw, state)
                    state = gate.expected()
                    offer = gate.issue(state)
                if case == "cross_run":
                    raw = proposal(self.gate().issue(state))
                if case == "copy":
                    offer = replace(offer)
                if case == "concurrent":
                    with self.assertRaises(ValueError):
                        gate.issue(state)
            with (patch("guarded_form.monotonic", return_value=40 if case == "timeout" else 11),
                  self.subTest(case=case), self.assertRaises(ValueError)):
                gate.accept(offer, raw, state)
            with self.assertRaises(ValueError):
                gate.issue(state)

    def test_models_cannot_enter_step_mode_or_receive_the_form(self):
        for mode in (*MODELS, "reference"):
            guest = AndroidSelector(mode, Path("test-adb"), "a" * 64)
            with patch.object(AndroidSelector, "_launch") as transport:
                with self.assertRaises(ValueError):
                    guest.form(None)
                transport.assert_not_called()
            if mode in MODELS:
                with self.assertRaises(ValueError):
                    AndroidSelector(mode, guest.adb, guest.dex_sha256, steps=True)

    def test_limits_on_guest_output(self):
        guest = AndroidSelector("reference", Path("test-adb"), "a" * 64, steps=True)
        gate = self.gate()
        offer = gate.issue(gate.expected())
        for raw in (b"x" * 1025, b"\xff"):
            with patch.object(AndroidSelector, "_launch", return_value=(raw, 1)), self.assertRaises(ValueError):
                guest.form(offer)
