"""Serving-side hooks for a single supervised four-block selection trial.

Use a trusted, serial dispatch boundary. This module never reads model answers
from disk, imports a grader, calls an endpoint or chooses a model.
"""
from functools import wraps
from hashlib import sha256
import json
import os
from pathlib import Path
import re
import secrets
from threading import Lock
import time

from planner_action import strict_object


REFERENCE = Path(__file__).resolve().parents[2] / "docs/contracts/browser-nemotron-checkpoints.json"
SCHEDULE = (("stock", 0), ("armin", 0), ("armin", 1), ("stock", 1))
PINS = {"weights", "quantization", "runtime", "template", "tokenizer", "served_identity",
        "sampling", "execution_environment"}
POLICY = dict(observation="synthetic_text", tool_parser="none", input_limit=1024, output_limit=128,
              context=4096, independent_contexts=True, assisted=False, fallback=False, tools=False)


def _check(condition):
    if not condition:
        raise ValueError("inconsistent serving observation")


def _encoded(obj):
    return json.dumps(obj, sort_keys=True, separators=(",", ":"), allow_nan=False).encode("ascii")


def _digest(data):
    return sha256(data).hexdigest()


def _rendered(ids):
    """Snapshot the final unpadded sequence at admission, including special tokens."""
    if ids is None:
        return 0, None  # Explicit failure before inference, checked at completion.
    _check(type(ids) in (list, tuple) and 1 <= len(ids) <= POLICY["input_limit"])
    ordered = tuple(ids)
    _check(all(type(i) is int and 0 <= i < 2**31 for i in ordered))
    return len(ordered), _digest(_encoded(ordered))


def _packet(path, digest):
    # Keep only correlation IDs and prompt hashes, never the grading key.
    with path.open("rb") as stream:
        data = stream.read(16 * 8192 + 1)
    _check(len(data) <= 16 * 8192 and _digest(data) == digest)
    rows = data.splitlines(keepends=True)
    _check(len(rows) == 16)
    prompts = []
    for raw in rows:
        row = strict_object(raw.decode("ascii"), 8192)
        _check(set(row) == {"id", "prompt"} and _encoded(row) + b"\n" == raw
               and type(row["id"]) is str and re.fullmatch("r[0-9a-f]{12}", row["id"])
               and type(row["prompt"]) is str and row["prompt"])
        prompts.append((row["id"], _digest(row["prompt"].encode("utf8"))))
    return prompts


def _append(path, record):
    with path.open("ab") as stream:
        stream.write(_encoded(record) + b"\n")
        stream.flush()
        os.fsync(stream.fileno())


def _once(method):
    """A failed observation poisons this trial. Never retry or omit an event."""
    @wraps(method)
    def wrapped(self, *args, **kwargs):
        with self._lock:
            _check(self.phase != "failed")
            try:
                return method(self, *args, **kwargs)
            except BaseException:
                self.phase = "failed"
                self._answers.clear()
                # Even an extra dispatch after block four invalidates the direct log.
                # The checker rejects this marker as an unexpected observation.
                _append(self.observations, {"invalidated": True})
                raise
    return wrapped


class Observer:
    """One instance spans all blocks, including model changes. Calls must be serialized."""

    def __init__(self, destination, *, packets, packet_sha256, warmup_sha256, clock=time.monotonic_ns):
        self.digests = tuple(packet_sha256)
        _check(len(packets) == len(self.digests) == 2 and len(set(self.digests)) == 2)
        self._halves = [_packet(p, d) for p, d in zip(packets, self.digests, strict=True)]
        _check(all(len({row[i] for group in self._halves for row in group}) == 32 for i in (0, 1)))
        _check(type(warmup_sha256) is str and re.fullmatch("[0-9a-f]{64}", warmup_sha256))
        self.warmup_hash = warmup_sha256
        self._candidates = json.loads(REFERENCE.read_bytes())["candidates"]
        self._clock = clock
        self._lock = Lock()
        self._salt = secrets.token_bytes(32)
        self._seen = set()
        self._answers = bytearray()
        self._baseline = {}
        self._inputs = {}
        self._revisions = {}
        self._latest_ns = 0
        self.phase = "idle"
        self.completed = 0
        destination.mkdir(mode=0o700, exist_ok=False)
        self.requests = destination / "requests.jsonl"
        self.observations = destination / "observations.jsonl"
        for path in (self.requests, self.observations):
            path.touch(mode=0o600, exist_ok=False)

    def _now(self):
        n = self._clock()
        _check(type(n) is int and n > 0 and n >= self._latest_ns)
        self._latest_ns = n
        return n

    def _opaque(self, actual):
        # One salt and namespace for both kinds across all four blocks.
        # The same actual identifier must never become two distinct observations.
        _check(type(actual) is str and 0 < len(actual) <= 1024 and actual == actual.strip())
        return _digest(self._salt + actual.encode("utf8"))[:32]

    def _sample(self, effective):
        # Compare the independently measured values with the reference. No defaults.
        ref = self._candidates[self.variant]
        _check(type(effective) is dict and set(effective) == set(ref) | PINS | set(POLICY))
        expected = {**ref, **POLICY}
        _check(_encoded({k: effective[k] for k in expected}) == _encoded(expected))
        _check(all(type(effective[k]) is str and re.fullmatch("[0-9a-f]{64}", effective[k]) for k in PINS))
        observed = effective.copy()
        for prior, sample in self._baseline.items():
            if prior == self.variant:
                _check(observed == sample)
            else:
                _check(all((sample[k] != observed[k]) == (k in ("weights", "served_identity")) for k in PINS))
        return observed

    @_once
    def warmup(self, sequence, procedure, effective):
        """Call immediately before the observed warm-up. Do this even for B's second block."""
        _check(self.phase == "idle" and type(sequence) is int and sequence == self.completed + 1 <= 4)
        _check(type(procedure) is bytes and procedure and _digest(procedure) == self.warmup_hash)
        self.variant, self.half = SCHEDULE[sequence - 1]
        self._baseline[self.variant] = self._sample(effective)
        self._warm_start = self._now()
        self.phase = "warming"

    @_once
    def warmup_finished(self, *, ok):
        self._warm_finish = self._now()
        _check(self.phase == "warming" and ok is True and self._warm_finish > self._warm_start)
        self.phase = "sampling"

    @_once
    def ready(self, effective):
        """Supply a new runtime sample taken after warmup_finished returned."""
        _check(self.phase == "sampling")
        before = self._sample(effective)
        self._requests_digest = sha256()
        self._block = dict(schema="grove-nemotron-observation-v2", sequence=self.completed + 1,
                           suite_sha256=self.digests[self.half], warmup_sha256=self.warmup_hash,
                           warmup_started_ns=self._warm_start, warmup_finished_ns=self._warm_finish,
                           warmup_ok=True, before=before, before_ns=self._now())
        self._position = 0
        self.phase = "ready"

    @_once
    def dispatch(self, prompt, effective, *, request_id, context_id, fresh_context, input_ids):
        """Observe the final model input at dispatch. Never reconstruct it from usage."""
        _check(self.phase == "ready" and self._position < 16 and fresh_context is True)
        revision, digest = self._halves[self.half][self._position]
        _check(type(prompt) is str and len(prompt) <= 8192 and _digest(prompt.encode("utf8")) == digest)
        sample = self._sample(effective)
        identities = self._opaque(request_id), self._opaque(context_id)
        for key in identities:
            _check(key not in self._seen)
            self._seen.add(key)
        size, fingerprint = _rendered(input_ids)
        if fingerprint is not None:
            _check(self._inputs.setdefault(revision, (size, fingerprint)) == (size, fingerprint))
            _check(self._revisions.setdefault(fingerprint, revision) == revision)
        self._revision = revision
        self._event = dict(schema="grove-nemotron-request-v2", sequence=self.completed + 1,
                           input_count=size, input_sha256=fingerprint,
                           position=self._position + 1, suite_sha256=self.digests[self.half],
                           effective_sha256=_digest(_encoded(sample)), prompt_sha256=digest,
                           request_id=identities[0], context_id=identities[1], fresh_context=True,
                           started_ns=self._now())
        if self._position == 0:
            self._start = self._event["started_ns"]
        self.phase = "running"

    @_once
    def complete(self, *, request_id, context_id, attempts, fallback, output, status, input_tokens, output_tokens):
        """Observe the original completion or explicit failure before forwarding it to the adapter."""
        finish = self._now()
        _check(self.phase == "running" and type(attempts) is int and attempts == 1 and fallback is False)
        event = self._event
        _check(event["request_id"] == self._opaque(request_id) and event["context_id"] == self._opaque(context_id))
        duration = finish - event["started_ns"]
        _check(0 < duration and duration // 1_000_000 <= 2**31 - 1)
        _check(type(output) is str and len(output) <= 8192 and type(status) is str
               and status in ("ok", "timeout", "error", "over_budget"))
        _check(all(type(v) is int and 0 <= v <= 2**31 - 1 for v in (input_tokens, output_tokens)))
        _check(input_tokens == event["input_count"])
        if event["input_sha256"] is None:
            _check(status != "ok" and output_tokens == 0 and output == "")
        if status == "ok":
            _check(0 < input_tokens <= POLICY["input_limit"] and 0 < output_tokens <= POLICY["output_limit"]
                   and duration <= 180_000_000_000)
        row = _encoded(dict(id=self._revision, output=output, input_tokens=input_tokens,
                            output_tokens=output_tokens, latency_ms=duration // 1_000_000, status=status))
        _check(len(row) < 8192)
        output.encode("utf8")
        event.update(finished_ns=finish, attempts=attempts, fallback=fallback, response_sha256=_digest(row))
        _append(self.requests, event)
        self._requests_digest.update(_encoded(event) + b"\n")
        self._answers.extend(row + b"\n")
        self._position += 1
        self.phase = "ready"
        # Only these timings accompany the original result through the transport.
        return event["started_ns"], finish

    @_once
    def close_block(self, effective):
        """Seal an independent digest of the expected result file without opening that file."""
        _check(self.phase == "ready" and self._position == 16)
        after = self._sample(effective)
        block = self._block
        header = dict(schema="grove-selection-pair-v1", track="bounded_gateway_planner",
                      inference="lab_host", start="warm", sequence=block["sequence"],
                      suite_sha256=block["suite_sha256"], started_ns=self._start,
                      finished_ns=self._event["finished_ns"], **POLICY,
                      **{key: after[key] for key in PINS})
        digest = sha256(_encoded(header) + b"\n")
        digest.update(self._answers)
        self._answers.clear()
        block.update(after=after, after_ns=self._now(), result_sha256=digest.hexdigest(),
                     requests_sha256=self._requests_digest.hexdigest())
        _append(self.observations, block)
        self.completed += 1
        self.phase = "done" if self.completed == len(SCHEDULE) else "idle"
