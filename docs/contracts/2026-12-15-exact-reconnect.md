# Rejoining the same Hermes conversation • 15 December 2026

Signal Grove can follow a conversation again automatically only when the authenticated host can still prove the same live session, route and transcript. A changed or evicted conversation needs a fresh review. The [0.23.6 patch](../../scripts/native/hermes-0.23.6-exact-reconnect.patch) is an isolated, optional candidate. It has no live activation.

## Why the host needs a separate check

The [upstream review](2026-12-15-p0-upstream-impact.md) found that an ordinary `session.resume` can resolve an alias or a new lineage owner and run the opening hook before the phone receives a snapshot. Even a preceding `session.events.since` can adopt or restore a missing session through dispatch or authorization. Checking the reply on Android alone leaves both paths open.

The [adapter](../../scripts/native/session_exact_reconnect.py) is disabled by default. Only trusted host setup can call `gateway.session_exact_reconnect.install(authority)` in memory for that authority. A replacement authority needs separate setup. No request can enable the feature. The authenticated `runtime.describe` response advertises `session-reconnect-exact-v1` in `capabilities` only to the matching host owner with read and submit rights on a registered transport.

## Wire sequence

Use a new dedicated socket for one conversation. Verify the runtime, current inventory row, previous consent and saved checkpoint before starting. Both new methods take the same five fields. Use the original checkpoint in both requests, even if the first reply contains new events.

| Field | Meaning |
| --- | --- |
| `session_id` | Full logical session ID. A short local hint, title or latest selector cannot substitute. |
| `instance_id` | Instance string from the saved owner identity, verified against this host. |
| `authority_epoch` | Positive integer for that authority. |
| `replay_epoch` | Saved event stream epoch string. |
| `last_sequence` | Nonnegative integer for the last reconciled event. |

1. `session.reconnect_probe` reads only an already live, authorized conversation. It returns `CanonicalEventsResult` with the usual replay fields and open requests. A gap or missing stream requires review. Keep these provisional events out of the visible feed and leave the saved checkpoint unchanged.
2. The next RPC on this socket must be `session.reconnect_exact`. Any intervening RPC spends the proof. The host rechecks the owner, grants, authority, transport, live object, logical identity, route, physical transcript target and continuous replay. After the native wait, it checks again under the event stream lock before registering the viewer. The native fanout catches up from the end of the probe. Success returns `CanonicalSnapshot` with messages omitted. This path skips alias lookup, adoption, opening hooks, profile policy refresh and launch overrides.
3. Reconcile `session.events.since` from the original checkpoint. Verify the probe prefix and the acknowledged snapshot watermark before showing the merged events. The host checks the exact subscription before any restore path. The socket remains bound to that join for replay even after detach or a failed snapshot. Use a new socket for a new review.

The host checks the entire suffix across execution generations against the [Android replay window](../../app/src/main/java/org/hermesmobile/app/data/CanonicalReplayWindow.kt). It allows at most 256 events and 256 KiB per compact UTF-8 event. The response must also fit 2 MiB including its envelope and open requests. Oversized probes and later reads return an empty snapshot-required result. A late tail that crosses a bound before the join causes a guard refusal before subscription.

Exact joins leave the background-work fence in place and skip the deferred-pick re-ask that can schedule another drain. The snapshot includes `info.cwd` only when the same live local source has an authorized adapter policy, a verified route and no pending workspace change. It never loads new inventory, resolves a path or uses the working directory to infer worker identity.

An ordinary replay cannot arm a reconnect. Existing clients keep their normal explicit opening and replay behavior. Automatic recovery must never fall back to `session.resume` or resubmit a prompt. A successful rejoin still has native attachment effects, including viewer presence and possible cancellation of a pending close.

## Refused or uncertain

Only this exact error object for `session.reconnect_exact` confirms that a guard rejected the join before subscription. A client may release the pending local opening claim and ask for review.

```json
{"code":4001,"message":"exact_reconnect_refused","data":{"reason":"exact_reconnect_refused","attached":false}}
```

Missing capability or a failed probe stops recovery before the opening claim. After the join is attempted, treat a timeout, transport loss, malformed result, generic refusal or a similar error without the exact structured evidence as uncertain. Retain any accepted snapshot acknowledgement even if replay then fails. The refusal flag speaks only to this subscription attempt. It says nothing about earlier messages or approval outcomes.

## Reproduction

Start from a disposable LF copy of the composed Hermes 0.23.6 candidate through [reply phases](2026-12-15-reply-phases.md). Verify that layer and its tests first. The reply-phase route fixture pins the earlier `session_controls.py`, which this layer changes. Follow the same hash-check and application procedure with `stem = "hermes-0.23.6-exact-reconnect"` and the [four-file manifest](../../scripts/native/hermes-0.23.6-exact-reconnect.preimages.json). Require all three existing preimages and the absence of `gateway/session_exact_reconnect.py`. Verify every postimage and the reverse application. Patch SHA-256 is `1fc6a98cd661485847bd48fcebb258178c6782d5a14b8fe53174417aa0c22d3a`.

Use a disconnected environment with disposable profile homes, pytest, pytest-asyncio and the composed tree and its test helpers first on the import path. The [fixture](../../scripts/native/hermes_0236_exact_reconnect_fixture.py) uses synthetic one-time tickets and in-memory WebSocket frames through the Webapp handler.

```sh
python -B -m pytest -q -p no:cacheprovider --noconftest scripts/native/hermes_0236_exact_reconnect_fixture.py
```

The fixture checks the installed source hashes and the standalone adapter bytes. It holds one simulated local request, publishes a prefix and a tail across the join and checks a single original admission and completion. It covers disabled and incompatible requests, socket and transport changes, replay gaps, lost grants, eviction, route and physical tip changes around the attachment wait, profile changes, stream replacement, post-join failures, detach and a normal explicit opening.

All 33 focused checks passed in the isolated Windows run. They include a stored `awaiting_confirm` model choice, two generations reaching 256 events, refusal of a 257th event, oversized UTF-8 events and batches, late overflow during attachment and workspace disclosure checks. Independent forward and reverse application matched all four file hashes across 19 patch hunks.

These observations cover a synthetic local conversation. Live Pi activation, external messaging lanes, real plugins, a phone changing networks and compatibility with other Hermes versions remain unverified. Keep the candidate disabled outside the isolated environment pending separate review, backup and rollback planning.
