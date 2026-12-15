# Shared chat reply phases • 15 December 2026

**Isolated Hermes 0.23.6 proof.** The [adapter](../../scripts/native/admission_reply_phases.py) adds two optional observations to a disposable SQLite profile. Importing it installs nothing. The [fixture](../../scripts/native/hermes_0236_reply_phases_fixture.py) verifies that the gateway advertises no new capability and refuses the proposed RPC. Keep live registration off until the producer and access checks are integrated and reviewed.

## What the observations prove

| Kind | Trusted source | Safe interpretation |
| --- | --- | --- |
| `text_started` | Immediately after the managed worker publishes a nonblank `message.delta`, read only the last frame under the current stream lock. Require the exact stamped session, admission, authority epoch, generation, replay epoch and sequence. | Reply text started. A later tool can still run. |
| `saving_reply` | The maintained consumer has received a nonblank ordinary assistant answer and is about to append it. Explicitly reject failed, interrupted or internal turns. | Saving the reply. Publication still needs its own confirmation. |

These are adjunct facts. Neither event proves tool completion, terminal success, delivery, voice generation or playback. A nonstreaming provider can yield only the save observation. Never infer writing from typing timers, tool returns, commentary, private reasoning, provider health or a gateway ping. Adding an ordinary event subscriber can change the native publisher’s delivery result. This adapter reads the current ring without joining the fanout.

## Proposed attached read

Negotiate `admission-reply-phases-v1` alongside `admission-activity-v2`. The proposed `prompt.activity.phases` parameters are exactly `session_id` and `admission_id`. Empty evidence returns `{"phases":null}`. A populated response has this shape.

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

The proof calls the existing `AuthorityConnection._attached_activity` helper. It rechecks the live authority, principal, transport, original subscription and submit grant across the database read. It withholds settling and unknown claims. A terminal projection also requires the corresponding V2 terminal record.

Run the fixture in a disposable Hermes 0.23.6 environment with the reviewed V2, attached activity, health and facts layers, the upstream test helpers, pytest and pytest-asyncio. Use an isolated home, writable temporary profile and disabled external I/O. Run from the Signal Grove repository with the Hermes assembly on the test import path.

```sh
python -B -m pytest -q -p no:cacheprovider --noconftest scripts/native/hermes_0236_reply_phases_fixture.py
```

All 32 focused tests passed independently and again alongside 41 existing native activity checks. The combined run passed 73 tests. The existing checks alone also passed 41 tests and reproduced a terminal media cleanup error after storage closed. The focused run logged no such error. The recovery test now joins the authority’s pending work with a timeout before leaving its temporary store. With that change, all 73 checks passed together without the cleanup error. Live shutdown acceptance remains open.

The tests use real SQLite claims, V2 tool records, a native event ring, synthetic actor identities, synthetic output and a simulated pre-append callback. They cover two readers, a held read at 257, return at 258, observations on an empty V2 tail, terminal at 384, reconnect after database reopen, backwards wall time, duplicate callbacks, competing settlement, storage failure, hidden rows, foreign claims and permission changes. No model, managed child, live dispatcher, network transport or physical phone ran here. Before deployment, move the SQLite access behind the native repository interface, wire and time the trusted callbacks, review schema migration and rollback, and validate the negotiated transport and device handoff.
