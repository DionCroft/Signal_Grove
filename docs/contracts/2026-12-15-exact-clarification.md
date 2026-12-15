# Answering one open clarification from an attached chat

**Isolated Hermes 0.23.6 candidate, 15 December 2026.** The [opt-in patch](../../scripts/native/hermes-0.23.6-exact-clarify.patch) allows an owner to answer one open-text question through the current authenticated session. Existing clients retain their original `clarify.respond` and `clarify.lock` behavior.

## Why a separate review is necessary

Hermes creates a short clarification ID in `gateway/run_turn_runner.py`. The native registry in `approval/clarify_gateway.py` indexes waiters by that ID. The original session projection checks the waiter's event, then resolves by ID. An ID alone cannot disambiguate a replaced waiter or prove that a replayed request is still open.

The new path checks the original registration, current execution, owning principal, live subscriber, native route, actual pending wait and question fingerprint. Resolution uses the native lock for both the identity check and the single answer. Any duplicate registration of the same ID on that claim disables it. Tracking stops above 64 distinct IDs per claim. The ordinary approval mechanism remains separate.

## Client contract

Use this path only when `runtime.describe` advertises `clarify-exact-v1`. The signed-in host owner must already be attached with both `session:read` and `session:respond` on the original socket, profile and queued admission. Neither method restores a session. Caller-specified profiles are rejected.

1. Read the existing `session.resume` prompts and subsequent `clarify.request` events. Review only the current generation's `kind=clarify` row with an empty `choices` array, `multi_select=false` and a complete open question. Dismiss the exact row on `clarify.settled`. Exclude managed forwarding, choice lists, batch questions, skipped answers and separate secret or privileged prompts.
2. Call `clarify.current` with exactly `session_id`, `execution_generation` and `prompt_id`. The generation is a positive integer, the prompt ID is 10 lowercase hex digits and the session ID is a nonempty string of at most 256 characters. The server echoes those three fields. Only `status=pending` supplies a `review_id` of 32 lowercase hex digits and a `question_sha256` of 64 lowercase hex digits. Compare the digest of the **exact UTF-8 bytes** of the displayed question without trimming, translation or normalization. Require all identities and the digest to match before enabling an answer.
3. A review lasts at most 120 seconds. Opening a new one on the same socket replaces it. The underlying wait, grant, subscription, running generation or owner may expire first. Recheck the foreground review and reserve a private one-shot marker before sending. Keep review tokens and answers out of logs, backups and notifications.
4. To answer, call `clarify.respond_exact` once with the same three fields plus `review_id` and `answer`. The text must contain a non-whitespace character and fit within 4,096 UTF-8 bytes. Only LF is permitted among control characters. Blank text and native cancellation or skip sentinels are rejected. The same size and character checks apply to questions. A redacted projection differing from the original text is ineligible.
5. The answer response echoes only the three identity fields and `status`. A matching `resolved` acknowledges acceptance by that native waiter. `unavailable`, malformed data or a refusal gives no confirmation. If the response is lost, show the answer as unconfirmed. **Never automatically repeat an answer or submit it as a new chat turn.** A closed request cannot establish who answered, what they said or whether work ran. The [approval outcome read](2026-12-15-approval-outcome.md) deliberately excludes clarification text.

The review holds one short-lived in-memory binding per connection. No new persistent question, answer, review or decision record is written. No answer or token is added to settlement events. Hermes still receives the answer and may use it in the ordinary tool result and conversation history.

## Verification

Apply this candidate **after** the approval outcome overlay in a disposable source tree. Require each [preimage](../../scripts/native/hermes-0.23.6-exact-clarify.preimages.json), including absence of the new module. Check the patch with `git -c core.autocrlf=false apply --no-index --check --whitespace=error`, then apply without `--check`. Verify all five postimages before import.

Use a temporary owner home, disabled external I/O, pytest-asyncio and no repository conftests. The [fixture](../../scripts/native/hermes_0236_exact_clarify_fixture.py) uses one-use Webapp tickets over in-memory WebSockets, a temporary SQLite store, a held synthetic turn and actual native waits. The managed case has only a synthetic callback. Checks cover overlapping reviews, lost response, reader changes, duplicate and foreign IDs, wait and ticket expiry, revocation, stale grants, UTF-8 bounds, server-side interruption, single-winner races and refusal to answer unsupported prompts.

All 81 checks passed on the applied sources with zero skips. These comprised 18 new Webapp cases, two unmodified upstream clarification checks and 61 prior approval, receipt, inbox and activity checks. Independent OpenRPC renders preserved all 71 earlier canonical methods and 960 existing schema definitions, adding two methods and four definitions. Both versions rendered deterministically in TypeScript. No TypeScript client was run.

No live gateway, model, external message, device or real worker was used. This evidence does not establish delivery of real tool prompts through a deployed gateway or the Android UI.
