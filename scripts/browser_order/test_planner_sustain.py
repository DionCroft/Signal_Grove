"""Complete synthetic 30-minute journals, without any phone, gateway or model calls."""
from hashlib import sha256
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from uuid import uuid4

from audit_android_sustain import check, read, series, MODELS, PACKET, LIBRARIES
from planner_constrained import export_bytes
from planner_selection_lab import batch


def fixture(name="lfm3", short=False):
    mode = "rehearsal" if short else "unplugged"
    n = 3 if short else 60
    rows = [dict(kind="start", schema="grove-sustain-v1", id=str(uuid4()), condition=name,
                 build="a" * 64, packet=PACKET, library=None if name == "idle" else LIBRARIES[mode],
                 model=MODELS[name], mode=mode, at_ms=0, sdk=26 if short else 37, duration_ms=n*30000)]

    def sample(t, kind):
        cost = {"idle": 1, "lfm3": 10, "qwen": 7}[name]
        return dict(kind=kind, at_ms=t, charging=short, plugged=int(short), low_memory=False,
                    interactive=True, brightness=120, brightness_mode=0, charge_uah=3000000-t//3000*cost,
                    level=84, thermal=None if short else 1, temp_deci_c=314, available_kib=3600000,
                    pss_kib=22000 if kind in ("baseline", "disposed") else 900000)

    rows.extend([sample(1, "baseline"), sample(2000, "ready")])
    for i in range(n):
        target = 2000+i*30000
        slot = dict(kind="slot", slot=i, row=i-50 if i >= 50 else i % 32,
                    start_ms=target, at_ms=target+800, status="idle")
        if name != "idle":
            slot.update(status="ok", sampled=20, native_ns=400000000, latency_ms=795,
                        first_ms=100 if i < 50 else 200, input_tokens=340)
        rows.append(slot)
        rows.extend(sample(t, "sample") for t in range(target+3000, target+30000, 3000))
    end = 2000+n*30000
    return rows + [sample(end, "end"), sample(end+40, "disposed"),
                   dict(kind="finish", reason="finished", at_ms=end+42)]


class SustainTests(unittest.TestCase):
    def test_workload_is_public_packet(self):
        self.assertEqual(PACKET, sha256(export_bytes(batch())).hexdigest())

    def test_minutes_and_matched_windows(self):
        result = check(fixture())
        self.assertEqual(len(result["minutes"]), 30)
        self.assertEqual(result["first_five"]["median_first_ms"], 100)
        self.assertEqual(result["last_five"]["median_first_ms"], 200)
        self.assertEqual(result["timing"]["sampled_per_decode_s"], 50)
        self.assertEqual(result["drain_uah"], 6000)
        self.assertEqual(result["minutes"][1]["outcomes"], {"ok": 2})

    def test_rehearsal_never_reports_drain(self):
        for model in MODELS:
            result = check(fixture(model, short=True))
            self.assertNotIn("drain_uah", result)
            self.assertEqual(result["slots"], 3)

    def test_idle_has_no_inference(self):
        result = check(fixture("idle"))
        self.assertIsNone(result["timing"]["sampled_per_decode_s"])
        self.assertEqual(result["timing"]["outcomes"], {"idle": 60})
        rows = fixture("idle")
        rows[3].update(sampled=1)
        with self.assertRaises(AssertionError):
            check(rows)

    def test_safety(self):
        for field, value in (("available_kib", 500000), ("charging", True), ("plugged", 2),
                             ("thermal", 3), ("thermal", None), ("level", 19), ("temp_deci_c", 410),
                             ("brightness", 110), ("brightness_mode", 1), ("interactive", False),
                             ("low_memory", True), ("level", True), ("charging", None)):
            rows = fixture()
            rows[35][field] = value
            with self.subTest(field=field, value=value), self.assertRaises(AssertionError):
                check(rows)

    def test_unknown_or_reversed_charge_never_becomes_a_result(self):
        for value in (None, 3010000):
            rows = fixture()
            rows[35]["charge_uah"] = value
            self.assertIsNone(check(rows)["drain_uah"])

    def test_bad_pins_or_scale(self):
        for field, value in (("build", ""), ("condition", "idle"), ("model", "0"*64),
                             ("packet", "a"*64), ("library", LIBRARIES["rehearsal"]),
                             ("duration_ms", 90000), ("sdk", 26)):
            rows = fixture()
            rows[0][field] = value
            with self.subTest(field=field), self.assertRaises(AssertionError):
                check(rows)

    def test_omitted_or_duplicated_slots_and_sample_gaps(self):
        rows = fixture()
        for broken in (rows[:3] + rows[4:], rows[:4]+rows[3:], rows[:5]+rows[7:], rows[:-1],
                       rows[:-3]+rows[-2:], rows[:-2]+rows[-1:], rows[:3]+rows[-3:]):
            with self.assertRaises(AssertionError):
                check(broken)

    def test_invalid_timing_or_output(self):
        for field, value in (("sampled", True), ("input_tokens", 1025), ("first_ms", None),
                             ("first_ms", 801), ("start_ms", 5000), ("native_ns", 900000000),
                             ("row", 3), ("sampled", 129), ("latency_ms", 801), ("output", "private")):
            rows = fixture()
            rows[3][field] = value
            with self.subTest(field=field), self.assertRaises(AssertionError):
                check(rows)

    def test_no_credit_for_limit_or_empty(self):
        rows = fixture()
        rows[3].update(status="limit", sampled=128)
        rows[13].update(status="empty", first_ms=None)
        result = check(rows)
        self.assertEqual(result["timing"]["outcomes"], {"ok": 58, "empty": 1, "limit": 1})
        self.assertEqual(result["timing"]["sampled_per_decode_s"], 50)
        self.assertIsNone(result["minutes"][0]["sampled_per_decode_s"])

    def test_interruptions_are_observed_but_ineligible(self):
        rows = fixture()
        stopped = rows[:5]+rows[-2:]
        stopped[-1]["reason"] = "background"
        result = check(stopped)
        self.assertEqual(result["outcome"], "background")
        self.assertNotIn("drain_uah", result)
        stopped[-1]["reason"] = "finished"
        with self.assertRaises(AssertionError):
            check(stopped)

    def test_raw_duplicates_and_partial_file(self):
        with TemporaryDirectory() as tmp:
            path = Path(tmp) / "test.jsonl"
            for data in (b'{"a":1,"a":2}\n', b'{}', b"", b'{"a":NaN}\n'):
                path.write_bytes(data)
                with self.assertRaises((ValueError, AssertionError)):
                    read(path)

    def test_matched_series(self):
        cases = ["idle", "qwen", "lfm3", "qwen", "lfm3", "idle", "lfm3", "idle", "qwen"]
        with patch("audit_android_sustain.read", side_effect=fixture):
            report = series(cases)
        self.assertEqual(report["drain_above_idle"]["lfm3"]["median_uah"], 5400)
        self.assertEqual(report["drain_above_idle"]["qwen"]["median_uah"], 3600)

    def test_series_rejects_mismatch_after_load(self):
        for key, value in (("level", 75), ("temp_deci_c", 350), ("thermal", 2)):
            runs = [fixture(name) for name in
                    ["idle", "qwen", "lfm3", "qwen", "lfm3", "idle", "lfm3", "idle", "qwen"]]
            runs[2][2][key] = value
            with self.subTest(key=key), patch("audit_android_sustain.read", side_effect=runs), \
                    self.assertRaises(AssertionError):
                series(range(9))

    def test_series_rejects_wrong_order_reuse_or_mismatch(self):
        runs = [fixture(name) for name in ["idle", "qwen", "lfm3", "qwen", "lfm3", "idle", "lfm3", "idle", "qwen"]]
        for key, value in (("level", 72), ("temp_deci_c", 340), ("id", runs[1][0]["id"]),
                           ("build", "b"*64), ("rehearsal", None), ("order", None)):
            altered = list(runs)
            altered[-1] = fixture("idle" if key == "order" else "qwen", short=key == "rehearsal")
            if value is not None:
                altered[-1][0 if key in ("id", "build") else 1][key] = value
            with self.subTest(key=key), patch("audit_android_sustain.read", side_effect=altered), \
                    self.assertRaises(AssertionError):
                series(range(9))


if __name__ == "__main__":
    unittest.main()
