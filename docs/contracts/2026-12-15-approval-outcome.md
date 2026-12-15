# Recovering an approval choice after reconnect

**Isolated Hermes 0.23.6 candidate, 15 December 2026.** A closed prompt can mean cancellation, expiry or an answer. The [active list](2026-12-15-approval-actionable.md) tells the owner which requests still need review. This separate [optional patch](../../scripts/native/hermes-0.23.6-approval-outcome.patch) lets an authorized viewer check a completed turn for confirmed native answers.

## Read from a signed-in viewer

Check `runtime.describe` for `approval-outcome-v1`. Use `approval.outcome` on the same explicitly attached session. The actor must be the current host owner, the original admission principal and a subscriber with `session:read`, `session:submit` and `session:approve` rights. The server checks attachment and authorization again after the read. The caller cannot choose a profile, supply a decision or use this method to attach a viewer.

Supply the original `session_id`, `admission_id`, `authority_epoch` and `execution_generation`. After a gateway restart use the claim's original epoch even though the current authenticated owner has a newer epoch. Every successful response echoes those fields.

| Request | Confirmed result | Unconfirmed result |
| --- | --- | --- |
| Four claim fields | `status` is `confirmed` and `decisions` contains up to 16 objects with only `prompt_id` and `choice` | `status` is `unknown` and `decisions` is empty |
| Also supply `prompt_id` | Echoes that ID with `status` of `confirmed` and `choice` of `once` or `deny` | Echoes that ID with `status` of `unknown` and no choice |

A list includes only confirmed answers for this turn. Never infer a choice from a missing row, a settled event, a completed turn, unsupported capability, invalid parameters or an authorization or transport failure. **A confirmed answer identifies neither a device nor a tool execution.** Leave uncertainty visible and never retry a decision automatically.

## What qualifies

1. Only a native queue entry with a fresh server-generated request ID can register a witness. It must match the exact current claim, waiter, route and generation. Duplicate registrations for an ID invalidate that ID. More than 16 tracked registrations disable evidence for that turn.
2. The existing native lock selects the winner. The same registered waiter must report a real resolution. A cancelled or interrupted wait can return a synthetic denial, which does not qualify. Managed-worker forwarding, other approval surfaces, permanent choices, clarification text and client-supplied IDs do not qualify.
3. The terminal SQLite transaction can record a completed, visible queued admission. The projection uses a dedicated `state_meta` namespace and stores only generated IDs and scoped digests. Each digest binds the profile, principal, session, admission, sequence, owner epoch, generation, request ID and choice. These are correlation values inside a trusted local store. They provide no encryption or protection against a compromised host. The projection retains at most 64 turns per store and removes evidence when the session's receipts retire.
4. Reading requires the exact admitted, claimed and terminal sequence, the original claim, the current runtime epoch and an intact matching record. Hidden and retired admissions are excluded. A crash before terminal commit, missing waiter observation, failed write or missing phase leaves the answer unconfirmed. No execution history, command, approval description, reason or connection credential is copied into this projection.

## Verification

- In a disposable copy of the combined maintained 0.23.6 source, apply [private watch](2026-12-15-private-watch.md), [active approvals](2026-12-15-approval-actionable.md) and [terminal facts](2026-12-15-terminal-reply-facts.md) first. Check the [13 file preimages](../../scripts/native/hermes-0.23.6-approval-outcome.preimages.json), including required absence for new files. Run `git -c core.autocrlf=false apply --no-index --check --whitespace=error` with the patch path. Apply without `--check` in that copy and verify every output hash before running anything.
- With a temporary home, external I/O disabled, pytest-asyncio enabled and repository conftests disabled, the [new fixture](../../scripts/native/hermes_0236_approval_outcome_fixture.py) passed 15 cases. These include fresh one-use Webapp tickets, two simultaneous viewers, cancellation and replacement, interrupted approval, lost acknowledgements, owner restart, detachment during a read, damaged data, write failure, rollback and bounded retention.
- The 23 prior approval, idle viewer, watch, receipt and upstream projection checks passed. Another 23 [terminal facts checks](../../scripts/native/hermes_0236_admission_facts_fixture.py) passed. All 61 passed on the applied files with no skips.
- In separate processes, the preimage build completed a synthetic turn with Deny and closed its SQLite store. The candidate reopened the same store with a fresh authority and fresh ticket. The schema fingerprint and original turn receipt were unchanged. Both reads returned unknown for the older decision. The candidate never reissued the turn. There is no schema migration or backfill.

The tests used in-memory WebSocket frames, a held synthetic turn, real native waiters and temporary SQLite in DELETE journal mode. They exercised no live gateway, real tool, model, worker grant, phone, newer upstream release or abrupt kill during settlement.
