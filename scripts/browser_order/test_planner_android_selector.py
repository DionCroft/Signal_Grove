"""Offline checks for the Android catalogue reply boundary, without a device."""
from hashlib import sha256
import json
from pathlib import Path
from subprocess import CompletedProcess
import unittest
from unittest.mock import patch

from android_selector import AndroidSelector, DEX, check_routes, decode
from planner_constrained import question as constrained
from planner_pages import read_catalogue, render_catalogue
from planner_selection import question, resolve


NONCE = "abcdef01" * 8
MODELS = ("qwen", "lfm3")


def packet(row):
    return json.dumps(row, ensure_ascii=False).encode("utf-8")


class AndroidSelectorTests(unittest.TestCase):
    def setUp(self):
        self.items, self.fields = read_catalogue(render_catalogue("sample-01"))
        self.probe = question(self.items, self.fields, NONCE)
        self.ids = list(self.probe.controls)
        self.index = self.ids.index(self.probe.expected["element"])

    def choice(self, element):
        return json.dumps([self.probe.revision + "." + element])

    def row(self, mode):
        header = dict(id=self.probe.revision, mode=mode)
        if mode == "reference":
            return dict(header, index=self.index)
        return dict(header, status="ok", input_tokens=291, output_tokens=22,
                    latency_ms=451, output=self.choice(self.ids[self.index]))

    def test_reference_maps_display_position_and_resolver_rechecks_row(self):
        for index, element in enumerate(self.ids):
            with self.subTest(index=index):
                row = dict(self.row("reference"), index=index)
                action, metrics = decode(self.probe, "reference", packet(row))
                self.assertEqual(json.loads(action),
                                 dict(op="choose", revision=self.probe.revision, element=element))
                self.assertEqual(metrics, {})
                if index == self.index:
                    self.assertEqual(resolve(self.items, self.fields, NONCE, action), index)
                else:
                    with self.assertRaises(ValueError):
                        resolve(self.items, self.fields, NONCE, action)

    def test_reference_rejects_non_integer_and_out_of_range_indices(self):
        for probe in (self.probe, question(self.items[:3], self.fields, NONCE)):
            for index in (-1, len(probe.controls), True, False, 1.0, "0", None):
                with self.subTest(index=index, size=len(probe.controls)), self.assertRaises(ValueError):
                    decode(probe, "reference", packet(dict(id=probe.revision, mode="reference", index=index)))

    def test_model_recognizes_a_single_offered_choice_and_retains_only_metrics(self):
        for mode in MODELS:
            for inputs, outputs, latency in ((1, 1, 0), (1024, 128, 180000)):
                with self.subTest(mode=mode, inputs=inputs):
                    values = dict(input_tokens=inputs, output_tokens=outputs, latency_ms=latency)
                    row = dict(self.row(mode), **values)
                    action, metrics = decode(self.probe, mode, packet(row))
                    self.assertEqual(resolve(self.items, self.fields, NONCE, action), self.index)
                    self.assertEqual(metrics, values)

    def test_stop_and_wrong_choices_never_resolve_to_a_valid_selection(self):
        other = self.ids[(self.index + 1) % len(self.ids)]
        for mode in MODELS:
            for name, op in (("stop", "stop"), (other, "choose")):
                with self.subTest(mode=mode, name=name):
                    row = dict(self.row(mode), output=self.choice(name))
                    action, _ = decode(self.probe, mode, packet(row))
                    self.assertEqual(json.loads(action)["op"], op)
                    with self.assertRaises(ValueError):
                        resolve(self.items, self.fields, NONCE, action)

    def test_malformed_unoffered_or_stale_model_text_is_empty_and_never_logged(self):
        fresh = question(self.items, self.fields, "0" * 64)
        valid = self.choice(self.ids[self.index])
        for mode in MODELS:
            for output in ("", "private note " + valid, valid + valid, valid[:-1], self.choice("unknown"),
                           json.dumps([fresh.revision + ".stop"]), json.dumps(self.probe.expected),
                           " " * 1024 + valid):
                with self.subTest(mode=mode, output=output[:30]):
                    action, metrics = decode(self.probe, mode, packet(dict(self.row(mode), output=output)))
                    self.assertEqual(action, "")
                    self.assertNotIn("output", metrics)
                    self.assertNotIn("private note", json.dumps(metrics))

    def test_model_envelope_requires_success_string_output_and_bounded_integer_metrics(self):
        bad = dict(status=("error", "timeout", None), output=(None, 0, False, {}),
                   input_tokens=(0, 1025, True, 1.0, "1"), output_tokens=(0, 129, True, 1.0, "1"),
                   latency_ms=(-1, 180001, False, 0.0, "0"))
        for mode in MODELS:
            for key, values in bad.items():
                for value in values:
                    with self.subTest(mode=mode, field=key, value=value), self.assertRaises(ValueError):
                        decode(self.probe, mode, packet(dict(self.row(mode), **{key: value})))

    def test_exact_keys_mode_and_revision_are_mandatory(self):
        for mode in ("reference", *MODELS):
            row = self.row(mode)
            for key in row:
                with self.subTest(mode=mode, missing=key), self.assertRaises(ValueError):
                    decode(self.probe, mode, packet({k: v for k, v in row.items() if k != key}))
            for changed in (dict(row, extra=True), dict(row, id=None), dict(row, mode="other")):
                with self.subTest(mode=mode, changed=changed), self.assertRaises(ValueError):
                    decode(self.probe, mode, packet(changed))
            for stale in (question(self.items, self.fields, "0" * 64),
                          question(self.items[::-1], self.fields, NONCE),
                          question(self.items, self.fields[::-1], NONCE)):
                with self.subTest(mode=mode, stale=stale.revision), self.assertRaises(ValueError):
                    decode(stale, mode, packet(row))
        with self.assertRaises(ValueError):
            decode(self.probe, "qwen", packet(self.row("lfm3")))
        with self.assertRaises(ValueError):
            decode(self.probe, "other", packet(dict(self.row("qwen"), mode="other")))

    def test_outer_bytes_reject_duplicate_fields_malformed_utf8_and_oversize(self):
        for mode in ("reference", *MODELS):
            raw = packet(self.row(mode))
            limit = raw.ljust(8192)
            self.assertTrue(decode(self.probe, mode, limit)[0])
            for invalid in (raw.decode(), bytearray(raw), limit + b" ", raw + raw, raw + b"\xff", b"[]", b"null",
                            raw[:-1] + b', "id": "' + self.probe.revision.encode() + b'"}'):
                with self.subTest(mode=mode, tail=invalid[-20:]), self.assertRaises(ValueError):
                    decode(self.probe, mode, invalid)
        oversized = packet(dict(self.row("qwen"), output="\u2603" * 3000))
        self.assertLess(len(oversized.decode()), 8192)
        with self.assertRaises(ValueError):
            decode(self.probe, "qwen", oversized)


class TransportTests(unittest.TestCase):
    digest = "a" * 64
    routes = "local 127.0.0.1 dev lo table local\nunreachable default metric 10"

    def setUp(self):
        self.items, self.fields = read_catalogue(render_catalogue("sample-01"))
        self.probe = question(self.items, self.fields, NONCE)
        self.reference = AndroidSelector("reference", Path("test-adb"), self.digest)
        self.mode = "reference"
        self.outputs = {
            "emu avd name": "grove_selector_26\nOK",
            "shell getprop ro.kernel.qemu": "1",
            "shell id -u": "2000",
            "shell getprop ro.product.cpu.abi": "x86_64",
            "shell getprop ro.build.version.sdk": "26",
            "reverse --list": "",
            "shell sha256sum " + DEX: self.digest + "  " + DEX,
            "shell settings get global wifi_on": "0",
            "shell settings get global mobile_data": "0",
            "shell settings get global airplane_mode_on": "1",
            "shell cat /sys/class/net/radio0/operstate": "down",
            "emu gsm status": "gsm data state: unregistered",
            "shell ip -4 route show table all": self.routes,
            "shell ip -6 route show table all": "local ::1 dev lo table local",
        }
        self.before, self.after = {}, {}
        self.sent = []
        transport = patch("android_selector.subprocess.run", side_effect=self.respond)
        self.transport = transport.start()
        self.addCleanup(transport.stop)

    def respond(self, cmd, *, input, capture_output, timeout):
        self.assertEqual(cmd[:7], ["test-adb", "-H", "127.0.0.1", "-P", "5072", "-s", "emulator-5578"])
        self.assertTrue(capture_output)
        self.assertGreater(timeout, 0)
        if cmd[7:9] == ["shell", "-T"]:
            self.assertEqual(cmd[9:], ["CLASSPATH=" + DEX, "/system/bin/app_process64", "/system/bin",
                                      "org.hermesmobile.app.local.AndroidCatalogue", self.mode])
            self.assertLessEqual(timeout, 30 if self.mode == "reference" else 210)
            self.sent.append(input)
            row = dict(mode=self.mode, id=self.probe.revision)
            if self.mode == "reference":
                row["index"] = list(self.probe.controls).index(self.probe.expected["element"])
            else:
                row.update(output=self.output, status="ok", input_tokens=250, output_tokens=15, latency_ms=345)
            raw = packet(row)
        else:
            self.assertEqual(input, b"")
            key = " ".join(cmd[7:])
            changes = self.after if self.sent else self.before
            raw = changes.get(key, self.outputs[key]).encode()
        return CompletedProcess(cmd, 0, raw)

    def test_reference_sends_one_public_view_between_two_offline_checks(self):
        raw, stats = self.reference.reference(self.probe)
        self.assertEqual(json.loads(raw), self.probe.expected)
        self.assertEqual(stats["offline_checks"], 2)
        self.assertEqual(len(self.sent), 1)
        digest, view = self.sent[0].decode().splitlines()
        self.assertEqual(digest, sha256(constrained(self.probe)["prompt"].encode()).hexdigest())
        self.assertEqual(view, self.probe.prompt.splitlines()[-1])
        self.assertNotIn(NONCE, view)

    def test_unverified_guest_or_connectivity_change_refuses_even_a_correct_answer(self):
        bad = {
            "emu avd name": "different\nOK",
            "shell getprop ro.kernel.qemu": "0",
            "shell id -u": "0",
            "shell getprop ro.product.cpu.abi": "arm64-v8a",
            "shell getprop ro.build.version.sdk": "35",
            "reverse --list": "host tcp:1234 tcp:1234",
            "shell sha256sum " + DEX: "0" * 64 + "  " + DEX,
            "shell settings get global wifi_on": "1",
            "shell settings get global mobile_data": "1",
            "shell settings get global airplane_mode_on": "0",
            "shell cat /sys/class/net/radio0/operstate": "up",
            "emu gsm status": "gsm data state: registered",
            "shell ip -4 route show table all": self.routes + "\ndefault via 10.0.2.2 dev eth0",
            "shell ip -6 route show table all": "local ::1 dev lo table local\n2001:db8::/64 dev wlan0",
        }
        for key, change in bad.items():
            for when in ("before", "after"):
                with self.subTest(command=key, when=when):
                    self.sent.clear()
                    self.before.clear()
                    self.after.clear()
                    getattr(self, when)[key] = change
                    with self.assertRaises(ValueError):
                        self.reference.reference(self.probe)
                    self.assertEqual(len(self.sent), int(when == "after"))

    def test_missing_route_evidence_and_loopback_defaults_refused(self):
        for routes in ("", "unreachable default metric 10", self.routes + "\ndefault dev lo table main"):
            with self.subTest(routes=routes), self.assertRaises(ValueError):
                check_routes(routes)

    def test_expired_budget_failed_or_oversized_exchange_has_no_retry(self):
        with patch("android_selector.monotonic", side_effect=[0, 31]), self.assertRaises(TimeoutError):
            self.reference.reference(self.probe)
        self.transport.assert_not_called()
        for failure in (CompletedProcess([], 1, b""), CompletedProcess([], 0, b"x" * 65537)):
            with self.subTest(status=failure.returncode):
                self.transport.side_effect = [failure]
                self.transport.reset_mock()
                with self.assertRaises(ValueError):
                    self.reference.reference(self.probe)
                self.transport.assert_called_once()
        self.assertFalse(self.sent)

    def test_model_cannot_enter_reference_path_or_reference_enter_observer(self):
        with self.assertRaises(ValueError):
            self.reference.observe(self.probe, self.items, self.fields, NONCE)
        for mode in MODELS:
            with self.subTest(mode=mode), self.assertRaises(ValueError):
                AndroidSelector(mode, Path("test-adb"), self.digest).reference(self.probe)
        self.transport.assert_not_called()

    def test_model_only_reports_grades_and_fails_closed_when_page_changes(self):
        other = next(k for k in self.probe.controls if k != self.probe.expected["element"])
        valid = json.dumps([self.probe.revision + "." + self.probe.expected["element"]])
        wrong = json.dumps([self.probe.revision + "." + other])
        for mode in MODELS:
            self.mode = mode
            model = AndroidSelector(mode, Path("test-adb"), self.digest)
            for raw, verdict in ((valid, "correct"), (wrong, "wrong"), ("private text", "invalid")):
                with self.subTest(mode=mode, verdict=verdict):
                    self.sent.clear()
                    self.output = raw
                    report = model.observe(self.probe, self.items, self.fields, NONCE)
                    self.assertGreaterEqual(report.pop("elapsed_ms"), 0)
                    self.assertEqual(report, dict(mode=mode, verdict=verdict, would_pass=verdict == "correct",
                                                  dex_sha256=self.digest, offline_checks=2, input_tokens=250,
                                                  output_tokens=15, latency_ms=345, dispatched=False))
                    self.assertEqual(len(self.sent), 1)
            self.output = valid
            with self.assertRaises(ValueError):
                model.observe(self.probe, self.items[::-1], self.fields, NONCE)


if __name__ == "__main__":
    unittest.main()
