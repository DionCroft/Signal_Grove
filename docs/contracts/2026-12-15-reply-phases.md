# Shared chat reply phases • 15 December 2026

**Isolated Hermes 0.23.6 candidate.** The [optional patch](../../scripts/native/hermes-0.23.6-reply-phases.patch) registers one attached read and observes the first confirmed text delta from the public managed worker. The [adapter](../../scripts/native/admission_reply_phases.py) is included byte-for-byte in the patch. Importing it, opening a conversation or reading progress leaves the producer disabled. There is no automatic activation or live deployment.

## What the observations prove

| Kind | Trusted source | Safe interpretation |
| --- | --- | --- |
| `text_started` | Immediately after the managed worker publishes a nonblank `message.delta`, read only the last frame under the current stream lock. Require the exact stamped session, admission, authority epoch, generation, replay epoch and sequence. | Reply text started. A later tool can still run. |
| `saving_reply` | Simulated callback only. A trusted consumer has received a nonblank ordinary assistant answer and is about to append it. Explicitly reject failed, interrupted or internal turns. | Saving the reply. Publication still needs its own confirmation. |

These are adjunct facts. Neither event proves tool completion, terminal success, delivery, voice generation or playback. A nonstreaming provider can yield only the save observation. Never infer writing from typing timers, tool returns, commentary, private reasoning, provider health or a gateway ping. Adding an ordinary event subscriber can change the native publisher’s delivery result. This adapter reads the current ring without joining the fanout.

## Attached read

Negotiate `admission-reply-phases-v1` alongside `admission-activity-v2`. The `prompt.activity.phases` parameters are exactly `session_id` and `admission_id`. Empty evidence returns `{"phases":null}`. A populated response has this shape.

```json
{
  "phases": {
    "ref": {"profile_id": "/fixture/home", "session_id": "history"},
    "admission_id": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    "sequence": 1,
    "authority_epoch": 7,
    "execution_generation": 4,
    "events": [
      {
        "event_id": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa:2:text_started",
        "kind": "text_started",
        "after_sequence": 258,
        "recorded_at_ms": 1700000000500
      },
      {
        "event_id": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa:2:saving_reply",
        "kind": "saving_reply",
        "after_sequence": 258,
        "recorded_at_ms": 1700000000400
      }
    ]
  }
}
```

- All objects are closed. Bind the profile, session, 32 lowercase hex admission ID, original admission sequence and exact positive claim epoch and generation. A later authority can read a settled original execution.
- Each snapshot contains one or two distinct observations. Accept either alone or text followed by save. Use a stable ID of `<admission>:<claim phase>:<kind>` and an anchor of `128 × claim phase + subordinal`. The subordinal is zero for the claim or 1–64 for the latest committed tool event. Match each anchor to the original V2 run and execution before displaying it.
- Anchors never decrease. Place facts after their anchors in the supplied order, even if the host clock moves backwards as in the example. A repeated ID must have exactly the same content. Keep the V2 cursor unchanged. A phase can arrive while the V2 page is empty.
- Voice retains its own per-admission, grant-checked status. The only synthesis trigger is a separate reviewed request. Reopening the conversation must never send another prompt, request generation or start playback.

## Isolation and evidence

The writer validates the executing claim and native session under its stream lock. The bounded SQLite transaction then requires the exact active epoch, started queue row, principal, visible payload, claim and generation. It stores a binding digest, admission ID, claim ordinal, tool anchor, kind and host timestamp. The observer stores no text, tool arguments, paths or audio. A missed write leaves missing evidence.

The isolated host must explicitly call `await gateway.session_reply_phases.install_managed(authority)` from trusted bootstrap code. This is an in-process opt-in for one authority, with no RPC for installation. It provisions the additive table on a tracked worker and checks the schema, dependent tables, foreign keys and active epoch. Only a ready producer bound to the same authority, profile, epoch and persistence handle can advertise the capability. A fresh authority requires its own explicit opt-in.

`prompt.activity.phases` belongs to the attachment-only method set. Requests cannot select a different profile or implicitly restore a session. The handler uses `AuthorityConnection._attached_activity` and checks the live authority, host owner, transport, exact subscriber, connection and both `session:read` and `session:submit` across the database read. It withholds settling and unknown claims. A terminal projection also requires the corresponding V2 terminal record.

`execute_managed` samples the replay watermark before a nonblank delta and requires the immediately following frame on that same ring. The delivery boolean can be false even for a published frame with no viewers. The tracked, bounded write runs after the native publisher releases its stream lock and runs at most once per worker. Late deltas following a result are ignored. No listener is registered.

## Reproducing the checks

Start with an isolated LF copy of the reviewed 0.23.6 candidate through [exact clarification](2026-12-15-exact-clarification.md), including its prerequisite overlays. Work only in a disposable, disconnected test environment with a temporary owner home. Require all three existing file hashes and the absence of `gateway/session_reply_phases.py` from the [manifest](../../scripts/native/hermes-0.23.6-reply-phases.preimages.json) before applying. The following example uses the Signal Grove root as the working directory and `HERMES_TEST_SOURCE` for the disposable source tree.

```python
from hashlib import sha256
import json, os, pathlib, subprocess

root = pathlib.Path(os.environ["HERMES_TEST_SOURCE"]).resolve(strict=True)
native = pathlib.Path("scripts/native").resolve()
stem = "hermes-0.23.6-reply-phases"
pins = json.loads((native / (stem + ".preimages.json")).read_bytes())
def verify(field):
    for key, record in pins.items():
        path = root / key
        if path.is_symlink() or not path.resolve().is_relative_to(root):
            raise ValueError(key)
        actual = sha256(path.read_bytes()).hexdigest() if path.exists() else None
        if actual != record[field]:
            raise ValueError(key)

verify("preimage_sha256")
git = ["git", "-c", "core.autocrlf=false", "apply", "--no-index", "--whitespace=error"]
for extra in (["--check"], [], ["--reverse", "--check"]):
    subprocess.run(git + extra + [str(native / (stem + ".patch"))], cwd=root, check=True)
verify("candidate_sha256")
```

With that tree and its test helpers first on the import path, pytest, pytest-asyncio and no repository conftests, run the [observer checks](../../scripts/native/hermes_0236_reply_phases_fixture.py) and [routed checks](../../scripts/native/hermes_0236_reply_phase_route_fixture.py).

```sh
python -B -m pytest -q -p no:cacheprovider --noconftest scripts/native/hermes_0236_reply_phases_fixture.py scripts/native/hermes_0236_reply_phase_route_fixture.py
```

The routed fixture verifies every imported postimage and the exact adapter copy. The real Webapp route runs with one-use synthetic tickets and in-memory WebSocket frames. It checks a detached read, one active request, a second viewer, settlement at V2 sequence 384 and an authority restart with new tickets, the original claim and no second execution. The managed worker test uses the actual frame loop with a synthetic child, reservation and result. It covers the disabled producer, hidden admissions, late deltas, failed writes and unchanged fanout. Other checks exercise grant loss, transport and subscriber changes, stale epochs, schema mismatch, duplicate callbacks, read races, hidden rows, reversed wall time, and recovery after reopening SQLite.

The standalone route run passed all 17 checks. The combined run passed 148 checks with zero skips, including those 17, the 32 original observer checks and 99 regression checks. Regression coverage included the native fixtures for exact clarification, approval outcome and reconnect, private idle and watch, prompt receipt selection, admission facts, health, latest activity, ordered activity, tool activity and waiting, plus the upstream shared clarification and approval projection tests. The test runtime selected SQLite DELETE journal mode. WAL-mode validation remains open.

The applied OpenRPC schema retained all 73 previous canonical methods and 964 schema definitions unchanged. It added one method and three definitions. OpenRPC and TypeScript rendering were deterministic. No TypeScript client was executed.

## Remaining deployment work

The private nonstreaming consumer is untouched. It supplies no text deltas, so it cannot report writing through this hook. A future private adapter may call `before_ordinary_save` only on a trusted, successful non-internal response immediately before appending the assistant answer. Check failure first, since an exception path may lack an interruption flag. Keep generated audio and final delivery on their separate receipt paths.

The isolated adapter still uses the pinned SQLite holder interface. Before activation, review migration, retention and rollback, move storage behind the native repository interface, verify bounded timing and shutdown, and test the real worker and phone handoff. No model, managed process, real dispatcher, external network, physical phone or live gateway ran here.
