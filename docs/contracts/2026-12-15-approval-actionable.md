# Checking active approvals after reconnect

**Isolated Hermes 0.23.6 candidate, 15 December 2026.** In two synthetic runs, a withdrawn approval still appeared in `approval.pending` after a disconnect, event replay and a second read. A replacement with identical text was waiting in the same execution generation. Reopening the live session pruned the old entry. A background monitor should not resume a chat to refresh its list.

## Read contract

The [opt-in patch](../../scripts/native/hermes-0.23.6-approval-actionable.patch) advertises `approval-actionable-v1` in `runtime.describe`. On the same authenticated socket, call `approval.actionable` with only `session_id`. Its `approvals` array uses the same request ID, command, description, choices and permanent-choice flag as `approval.pending`. Existing clients keep the original `approval.pending` and `approval.received` behavior.

The read requires `session:read` for a live session on the authenticated home. It rejects profile overrides and extra parameters. It pairs the current running generation with each matching prompt under the session event lock. A prompt needs a matching native queue entry on its route or a callable managed responder registered for that ID. The read leaves prompts, subscriptions and the event cursor unchanged.

The [Android gateway client](../../app/src/main/java/org/hermesmobile/app/network/CanonicalGatewayChannel.kt) uses this filtered read for discovery and again after replay when advertised. The [client tests](../../app/src/test/java/org/hermesmobile/app/CanonicalGatewayChannelTest.kt) cover an active request, withdrawal between reads, a missing advertised method and legacy hosts. A failure warrants a fresh check. Falling back to the legacy list on that connection could resurrect a withdrawn request. A read can race a later cancellation. Continue to require explicit review, the current owner and session, an exact match to the live prompt and generation, and a separate decision.

## Reproduction and limits

1. Start with a disposable copy of the combined Hermes 0.23.6 candidate and [private watch overlay](2026-12-15-private-watch.md). Check all three SHA-256 preimages against the [manifest](../../scripts/native/hermes-0.23.6-approval-actionable.preimages.json). Stop on any mismatch. Use LF line endings. Run `git -c core.autocrlf=false apply --check --whitespace=error` with the patch path before applying it with the same Git settings in the disposable copy. Verify every output hash.
2. Make the patched source and `scripts/native` importable. With an isolated temporary home, external I/O disabled and pytest-asyncio enabled, run the [reconnect fixture](../../scripts/native/hermes_0236_approval_reconnect_fixture.py), [idle fixture](../../scripts/native/hermes_0236_private_idle_fixture.py), [prompt receipt fixture](../../scripts/native/hermes_0236_prompt_receipt_selector_fixture.py), [watch fixture](../../scripts/native/hermes_0236_private_watch_fixture.py) and unchanged upstream `tests/gateway/test_authority_approval_projection.py`. Use the disposable root for pytest temporary files and disable repository conftests.

All 23 checks passed, with zero skips. The four new cases cover Allow once and Deny over fresh one-use Webapp tickets, native and managed prompt visibility, and orphan filtering. The test uses the native approval wait and cancellation paths, in-memory ASGI WebSocket frames and temporary SQLite. It replaces inference with a held synthetic turn, skips optional inventory probes and uses a synthetic managed callback. No tool or worker executes.

Both decisions dropped the successful RPC response before delivery. The cancelled ID and a wrong generation could not consume the replacement. Each run had one admission and one completed synthetic turn. Replay recovered both exact closures without repeating the decision. **Closure proves neither the choice nor execution.** The settlement event contains only the prompt ID and generation. The admission receipt describes the turn. A second device still needs a trusted decision receipt to learn which answer prevailed.

No live gateway, physical phone, process restart during a pending decision or newer upstream runtime was exercised here.
