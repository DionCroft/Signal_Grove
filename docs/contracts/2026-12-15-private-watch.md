# Trusted owner messages and completion notices for Hermes 0.23.6

The host can send an owner a note, a question or a fixed status for one specific request or scheduled run. These messages arrive in the existing local direct chat using the [private-note admission](2026-12-14-private-note-candidate.md) and [delivery read receipts](2026-12-14-owner-delivery-reads.md). They consume no model turn. A question is ordinary text and grants no permission. An unwatched request gets no extra notification.

Only host code may bind the authenticated actor, active authority and exact existing session. Run on that authority's event loop. The owner must retain read and submit access to this private chat. The host selects the trusted producer independently of any model output, prompts or links. No wire verb, approval handler, client-supplied flag, tool or external fallback is added.

## Send an owner message

```python
from gateway.session_private_producers import admit_owner_message

state = await admit_owner_message(
    authority, actor, ref,
    author='kat', kind='question',
    source_id=event.id, text=event.body,
)
```

Bind `author` to the trusted host producer (`hermes` or `kat`). The kind is `note` or `question`. Supply one stable ID from the producer's durable event record. Within a producer and destination, changing the kind or text under the same ID conflicts. Separate producers have distinct identities. The visible prefix and message together must fit 8,192 characters. Nothing fetches a URL. The text becomes part of the existing transcript under its normal access, retention and subsequent context rules. Keep secrets out of messages.

## Watch one owner request

Obtain explicit opt-in before submitting the original request. Preserve the selected chat and stable input ID in the host workflow.

```python
from gateway.session_private_watch import resume_private_completion

# This is the original trusted submission. Never issue a second prompt to enroll.
receipt = await authority.submit(actor, request, _watch_completion=True)
state = await resume_private_completion(
    authority, actor, request.ref,
    input_id=request.request_id, existing_only=False, wait_seconds=900,
)
```

The optional host keyword stores the enrollment fingerprint on the original admission. It participates in the payload digest. A repeat under the same request ID cannot opt in, remove the enrollment, or change the prompt. A normal prior request keeps its original receipt. The gateway verifies the watch marker against the profile, route, session, principal and request ID on claim and recovery. Public payloads cannot supply it.

Supervise the observer separately from the FIFO drain. The settlement callback only wakes the matching observer. It rechecks the authenticated receipt before emitting fixed text for a completed, failed or interrupted request. These notices describe the Hermes receipt. They make no claim that a worker action succeeded. Raw replies, source IDs and error details stay out of status text.

Waits are bounded to 0–3,600 seconds and default to 900 seconds. Zero samples the current receipt. Concurrent waits on one request are refused. An authority allows at most 64 simultaneous watches. For one-off observation on the current authority, `watch_private_completion(..., admission_id=receipt.admission_id)` requires no enrollment. That observer expires at timeout or restart.

## Recover without repeating work

An active observer is process-local. The enrolled admission survives a restart while the gateway retains its source record. Reauthenticate, reopen the same session and use the original host input ID.

```python
state = await resume_private_completion(authority, actor, ref, input_id=saved_input_id)
```

This default check only confirms an existing note. After a restart, a supervised continuation with `existing_only=False` may follow the same verified queued admission or post the missing notice for its settled result. It never submits or claims the original prompt. Do this only after reconciling the exact original receipt and the host workflow. A started request recovered as unknown requires manual reconciliation. No component scans chats, reconstructs credentials or retries work on its own.

All three producers return `queued` for a new committed private-note admission and `existing` for an exact earlier admission. Neither confirms display on a device. After an uncertain acknowledgment, use identical parameters with `existing_only=True`. Reconcile refusals against the source record before further action.

## Report one scheduled occurrence

```python
from gateway.session_private_producers import admit_scheduled_status

state = await admit_scheduled_status(
    authority, actor, ref, job_id=job_id, execution_id=execution_id,
)
```

This optional call needs an exact, settled built-in scheduler execution and the corresponding terminal cron admission. The frozen job must target its original local chat. The producer compares both outcomes and refuses mismatches, wrong destinations, unknown states and missing records. It sends a fixed status without the job name, prompt, execution ID, output or diagnostic. It never starts a job. Its notice is separate from the scheduler's ordinary delivery. Enroll only where an additional status is wanted.

## Isolated verification

Stage the combined Hermes 0.23.6 candidate with private notes and delivery reads. Verify the [preimages](../../scripts/native/hermes-0.23.6-private-watch.preimages.json), apply the [patch](../../scripts/native/hermes-0.23.6-private-watch.patch) in a disposable source tree and verify all five output hashes. A null preimage means the file must be absent. This patch replaces the earlier experimental watch patch.

Keep the native scripts folder importable. With private temporary homes and external I/O disabled, run pytest with the asyncio plugin on the [watch fixture](../../scripts/native/hermes_0236_private_watch_fixture.py), private-notes and delivery-reads fixtures, and native gateway tests `test_scheduled_delivery_identity.py` and `test_session_completion_media.py`.

On 15 December 2026 all 26 isolated checks passed. The tests used real SQLite admission and execution ledgers with synthetic sources, two authenticated viewers, fresh authorities reopening the same temporary store and simulated handler outcomes. They used DELETE journaling. The scheduler checks created and settled synthetic receipts without running a model, real job or worker. Separate-process power loss, production source enrollment, live Pi deployment and physical device delivery remain open.

The [idle-client fixture](../../scripts/native/hermes_0236_private_idle_fixture.py) adds two cases to the same isolated suite. All 28 checks passed with automatic queue processing and SQLite. A watcher without a live chat attachment recovered one independent question in an initially empty direct conversation. A second case recovered one opted-in completion alert. New one-use tickets recovered a dropped page and the exact read receipt. Wrong home, reused ticket, changed source content and stale identity checks were rejected. No query was resubmitted.

Run this fixture alongside the private-watch fixture with the same disposable runtime. It drives the real WebSocket upgrade and RPC handlers using in-memory ASGI frames. It leaves browser sign-in, TLS, Android polling, notification scheduling and host enrollment untested.

Before rollback, stop new enrollments, cancel observers and reconcile outstanding watched prompts and private-note admissions. Drain or resolve every pending row before removing support. Older consumers may refuse a watched prompt or treat a private note as a model turn.
