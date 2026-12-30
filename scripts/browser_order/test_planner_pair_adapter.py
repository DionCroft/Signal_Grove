"""Adapter tests with synthetic transport responses only."""
from hashlib import sha256
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from planner_pair_adapter import PINNED, POLICY, run_block


def encode(row):
    return (json.dumps(row, sort_keys=True, separators=(",", ":"), ensure_ascii=True) + "\n").encode("ascii")


def completion(index, **changes):
    start = 1_000_000_000 + index * 20_000_000
    return {**dict(output="Reply £1\n", status="ok", input_tokens=26, output_tokens=8,
                   started_ns=start, finished_ns=start + 12_999_999), **changes}


class PairAdapterTests(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(TemporaryDirectory()))
        self.questions = [dict(id=f"r{i:012x}", prompt=f"Question {i} · £\n  ") for i in range(16)]
        self.packet = self.root / "part.jsonl"
        self.data = b"".join(map(encode, self.questions))
        self.packet.write_bytes(self.data)
        self.pins = {key: sha256(key.encode()).hexdigest() for key in PINNED}
        self.received = []

    def generate(self, prompt):
        self.received.append(prompt)
        return completion(len(self.received) - 1)

    def block(self, subdir="block", **kwargs):
        options = dict(sequence=1, pins=self.pins, packet_sha256=sha256(self.data).hexdigest(),
                       generate=self.generate)
        return run_block(self.packet, self.root / subdir, **{**options, **kwargs})

    def test_only_raw_prompts_once_and_exact_ordered_rows(self):
        path = self.block(sequence=4)
        self.assertEqual(path, self.root / "block" / "result.jsonl")
        self.assertEqual(self.received, [q["prompt"] for q in self.questions])
        header = dict(POLICY, sequence=4, suite_sha256=sha256(self.data).hexdigest(), **self.pins,
                      started_ns=completion(0)["started_ns"], finished_ns=completion(15)["finished_ns"])
        rows = [dict(id=q["id"], output="Reply £1\n", status="ok", input_tokens=26,
                     output_tokens=8, latency_ms=12) for q in self.questions]
        self.assertEqual(path.read_bytes(), encode(header) + b"".join(map(encode, rows)))
        with self.assertRaises(FileExistsError):
            self.block()
        self.assertEqual(len(self.received), 16)

    def test_ineligible_settings_stop_before_any_invocation(self):
        for options in (dict(sequence=True), dict(sequence=0), dict(sequence=5), dict(pins={}),
                        dict(pins=dict(self.pins, runtime="A" * 64)), dict(pins=dict(self.pins, secret="a" * 64)),
                        dict(packet_sha256="0" * 64)):
            with self.subTest(fields=list(options)), self.assertRaises(ValueError):
                self.block(**options)
        self.assertEqual(self.received, [])
        self.assertFalse((self.root / "block").exists())

    def test_preflight_covers_entire_packet_even_with_matching_digest(self):
        prefix = b"".join(map(encode, self.questions[:-1]))
        last = self.questions[-1]
        invalid = [b"", b"\n", encode(last) * 2, encode(self.questions[0]), encode(last)[:-1],
                   encode(dict(last, prompt=1)), encode(dict(last, id="wrong")), encode(dict(last, prompt=" ")),
                   encode(dict(last, extra="unexpected")), encode(dict(last, prompt="x" * 8192)),
                   b'{"id":"r00000000000f","prompt":"q","prompt":"other"}\n',
                   b'{"id":"r00000000000f","prompt":"\\ud800"}\n',
                   encode(last).replace(b"\n", b"\r\n"), b"\xff\n", b"x" * (8192 * 16)]
        for i, suffix in enumerate(invalid):
            data = prefix + suffix
            self.packet.write_bytes(data)
            with self.subTest(i=i), self.assertRaises(ValueError):
                self.block(packet_sha256=sha256(data).hexdigest())
        self.assertFalse((self.root / "block").exists())
        self.assertEqual(self.received, [])

    def test_callback_cannot_replace_remaining_questions_or_header(self):
        original = self.pins.copy()

        def generate(prompt):
            if not self.received:
                self.packet.write_bytes(b"")
                self.pins.clear()
            return self.generate(prompt)

        data = self.block(generate=generate).read_bytes()
        self.assertEqual(self.received, [q["prompt"] for q in self.questions])
        header = json.loads(data.splitlines()[0])
        self.assertEqual(original, {k: header[k] for k in original})

    def test_explicit_failures_are_retained_without_retry(self):
        def generate(prompt):
            response = self.generate(prompt)
            i = len(self.received) - 1
            if i < 3:
                response.update(status=("timeout", "error", "over_budget")[i],
                                output="", input_tokens=0, output_tokens=0)
            return response

        rows = [json.loads(line) for line in self.block(generate=generate).read_bytes().splitlines()[1:]]
        self.assertEqual(len(self.received), 16)
        self.assertEqual([row["status"] for row in rows], ["timeout", "error", "over_budget"] + ["ok"] * 13)

    def test_abort_on_malformed_or_over_budget_success(self):
        values = [None, {}, completion(0, extra=1), completion(0, status="pending"), completion(0, status=None),
                  completion(0, started_ns=True), completion(0, finished_ns=1), completion(0, started_ns=0),
                  completion(0, output="x" * 8192), completion(0, output="\ud800"), completion(0, output=[]),
                  completion(0, input_tokens=1025), completion(0, input_tokens=False), completion(0, output_tokens=0),
                  completion(0, output_tokens=129), completion(0, input_tokens=0), completion(0, output_tokens=1.5),
                  completion(0, finished_ns=181_000_000_001), completion(0, status="error", input_tokens=-1)]
        for i, result in enumerate(values):
            directory = str(i)
            with self.subTest(i=i), self.assertRaises(ValueError):
                self.block(directory, generate=lambda prompt: result)
            self.assertFalse((self.root / directory / "result.jsonl").exists())
            self.assertEqual((self.root / directory / "journal.jsonl").read_bytes(),
                             encode(dict(dispatch=self.questions[0]["id"])))

    def test_overlapping_calls_and_transport_loss_leave_only_a_partial_journal(self):
        for abort in (False, True):
            def generate(prompt):
                self.received.append(prompt)
                if abort and len(self.received) == 2:
                    raise ConnectionError("synthetic loss")
                return completion(0)

            directory = self.root / str(abort)
            self.received.clear()
            with self.subTest(abort=abort), self.assertRaises(ConnectionError if abort else ValueError):
                self.block(str(abort), generate=generate)
            self.assertEqual(len(self.received), 2)
            self.assertFalse((directory / "result.jsonl").exists())
            journal = [json.loads(r) for r in (directory / "journal.jsonl").read_bytes().splitlines()]
            self.assertEqual(len(journal), 3)
            self.assertEqual(journal[1]["id"], self.questions[0]["id"])
            self.assertEqual(journal[-1], {"dispatch": self.questions[1]["id"]})
            with self.assertRaises(FileExistsError):
                self.block(str(abort))
            self.assertEqual(len(self.received), 2)


if __name__ == "__main__":
    unittest.main()
