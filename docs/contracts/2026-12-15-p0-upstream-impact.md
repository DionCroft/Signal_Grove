# P0 upstream impact review · 15 December 2026

**Keep both pins under review.** The [pinned reports](2026-12-15-upstream-paths.md) compare with `f0d94882`. Stable flags 450 handler keys, main flags 459. Of the 450 shared keys, 427 have identical before/after pairs and 23 differ. Each report has 60 missing symbols, including imports and helpers. Neither lists a removed mobile API route. The separate management path change is covered in the [messaging review](2026-12-15-messaging-compatibility.md).

## Saved conversations

Both pins forward [three new optional fields](https://github.com/NousResearch/hermes-agent/blob/0d1146454c1f98757ec420f14ab480c29dc8367e/gateway/platforms/api_server.py#L2469-L2475) on message rows. Android previously ignored `content_truncated`. A successful import of a shortened reply could [replace complete saved history](../../app/src/main/java/org/hermesmobile/app/data/Repositories.kt). The [HTTP projection](../../app/src/main/java/org/hermesmobile/app/network/HistoryReadProjection.kt) now refuses a visible user or assistant row when the field is present unless it is JSON `false`. Legacy rows omit it. Hidden and tool rows still count toward the page offset. Neither size field alone proves completeness. The [WebSocket reader](../../app/src/main/java/org/hermesmobile/app/data/CanonicalTranscript.kt) handles the [separate `truncated` field](https://github.com/NousResearch/hermes-agent/blob/fa49b1d5b6d0339d12539b5d41043a5dc33df76d/gateway/session_stored_reads.py#L290-L301).

The [HTTP reader delegates](https://github.com/NousResearch/hermes-agent/blob/fa49b1d5b6d0339d12539b5d41043a5dc33df76d/gateway/platforms/api_server.py#L2710-L2714) to `gateway/platforms/api_server_store.py`. Both trees identify Git blob `914f3fef3aef196a768ad039ecfb00b520834230` (9,071 bytes). I retrieved that exact [storage helper](https://github.com/NousResearch/hermes-agent/blob/0d1146454c1f98757ec420f14ab480c29dc8367e/gateway/platforms/api_server_store.py#L98-L157) separately and verified its Git blob and the adapter’s. The Android client requests oldest first with explicit offsets. The helper echoes the resolved session, limit, offset, order and returned row count. Only latest-first responses carry a continuation cursor and an explicit indicator for more pages.

An isolated probe exercised the pinned HTTP handler, cursor check, projection and response filter with synthetic storage and a pass-through compaction adapter. All 12 cases preserved the resolved ID, pagination and truncation flag. For each Android page size (500, 50, 5, 1), supply one assistant row and use offsets 0, 500 and 550 with the flag absent, true and false respectively. This checks forwarding. The underlying database page size, clipping behavior, compaction and real network requests still need runtime tests.

## Other API changes

I compared all 17 changed `api:` functions against the stock 0.23.6 archive used for the [isolated candidate](2026-12-14-private-messaging-verification.json). Both pins use identical `api_server.py` bytes. This comparison uses a different reference from the drift reports.

| Count | Comparison with 0.23.6 |
| ---: | --- |
| 2 | Message projection and delegated history read, above. |
| 5 | Session creation, fork, client message projection, job update and job response have unchanged function text. |
| 5 | Session listing, patch, delete, model lock and chat preparation now route thread work through a drain gate. Exercise shutdown while requests are in flight. |
| 4 | List, create, delete and run jobs add checks for missing cron callbacks. The [availability guard](https://github.com/NousResearch/hermes-agent/blob/0d1146454c1f98757ec420f14ab480c29dc8367e/gateway/platforms/api_server.py#L3244-L3258) still returns 501 when cron is unavailable. |
| 1 | [Session key validation](https://github.com/NousResearch/hermes-agent/blob/fa49b1d5b6d0339d12539b5d41043a5dc33df76d/gateway/platforms/api_server.py#L1650-L1668) requires the API bearer. [Android](../../app/src/main/java/org/hermesmobile/app/network/HermesApiClient.kt) sends that bearer with the optional memory scope. Keep management credentials separate. |

## Reopening a live conversation

On a fresh socket, a call to `session.resume` can trigger a new local opening. The [native hook test](https://github.com/NousResearch/hermes-agent/blob/0d1146454c1f98757ec420f14ab480c29dc8367e/tests/gateway/test_session_open_hook.py#L76-L105) distinguishes it from a reconnect. Both pins record a [prior replay](https://github.com/NousResearch/hermes-agent/blob/0d1146454c1f98757ec420f14ab480c29dc8367e/gateway/session_controls.py#L901-L918) on the socket and [skip the opening hook](https://github.com/NousResearch/hermes-agent/blob/fa49b1d5b6d0339d12539b5d41043a5dc33df76d/gateway/session_controls.py#L812-L847) when reattaching the same session.

[Messenger](../../app/src/main/java/org/hermesmobile/app/ui/MessengerLive.kt) now requires prior matching consent and a saved cursor for automatic recovery. [Android](../../app/src/main/java/org/hermesmobile/app/network/CanonicalGatewayChannel.kt) validates the first read before reserving the resume. It records a valid opening acknowledgement even if the later replay fails. Only the replay reconciled after attachment reaches the viewer. The snapshot must cover the first read and the overlapping events must match. Explicit reviewed openings retain their previous behavior.

I exercised the selected methods in isolation on stock 0.23.6, the 14 December composed candidate and both pins. All 12 cases matched the following observations. Each count is per source.

| Scenario on a fresh socket | Opening callback | Replay cursor passed to attach |
| --- | ---: | --- |
| Resume, then replay | 1 | None |
| Same session replay, resume, then replay | 0 | Same epoch, sequence 2 |
| Same replay, server resolves the resume to a different session | 1 | None |

To reproduce, isolate `AuthorityConnection.events_since`, `resume` and, where present, `_resume_local_info` from `gateway/session_controls.py`. Supply a local session and a synthetic actor with read and control. Start without subscriptions or prior detach. Return one contiguous event at sequence 2 for a cursor at 1. Stub authority, storage, stream, policy and hook dependencies. Count calls to the opening object's `fire` method and record `attach(replay_from=...)` for each sequence above. Both 0.23.6 versions still request profile hook refresh during same-session reconnect. The newer pins skip it.

Known changed identities and invalid replays require review. A remap during the resume call can still trigger an opening before Android rejects the different snapshot. Closing that race requires a host-side atomic identity check. These probes exercised method logic only. Real plugin callbacks, authentication, the [optional dashboard relay](https://github.com/NousResearch/hermes-agent/blob/0d1146454c1f98757ec420f14ab480c29dc8367e/hermes_cli/web_routers/chat_ws.py#L669-L683) and physical reconnects need separate tests.

## Follow-up on the maintained runtime

Signal Grove now requires a new review on stock hosts. The optional [exact reconnect patch](2026-12-15-exact-reconnect.md) for 0.23.6 checks the live owner and original checkpoint on a dedicated socket. The isolated host suite rejected remaps, evictions and oversized replays. It left deferred model choices untouched. This does not change the upstream findings or enable the patch on the Pi.

## Reproduce

Run `python -B scripts/verify_hermes_drift_evidence.py --stable stable.json --main main.json` with the two pinned CLI reports. Compare the keys and values of `mobile_relevant_changes.changed_used_handlers`. Filter keys beginning with `api:`. For each named function compare the Python AST line range from `lineno` through `end_lineno` in `gateway/platforms/api_server.py` against the 0.23.6 file (SHA-256 `7bc7b308dac36b3e6f6f8e4c7e5870972d2fb634d52cdc52880a8e962623c4a0`). Check `HistoryProjectionTest` and `ClosedHistoryContractTest.truncatedSecondPagePreservesSavedMessagesAndOriginalSession` using synthetic data. This review verified source bytes, report digests and function differences. Both upstream runtimes and the remaining handler groups still need validation.
