# Private messages from a trusted local Hermes producer

This experimental overlay adds a text and link producer for a conversation the authenticated owner already controls. It leaves the scheduler, the cron Inbox, approval routing, and the media grant system in place. The producer runs on the serving authority's event loop. The overlay registers no public send method, model tool or external delivery fallback.

## How the producer works

The host supplies its already authenticated actor, active authority, exact session reference and a persistent ID for the originating event. Never accept these bindings from the model, a message, a URL or an unauthenticated request. The owner must have both session read and submit privileges on the same local direct chat in the same profile. An operator on someone else's chat cannot use this path.

```python
from gateway.session_private_notes import admit_private_note

receipt = await admit_private_note(
    authority, actor, ref,
    event_id=event.id,
    text=event.body,
)
```

The source ID uses 1–128 ASCII letters, digits, periods, underscores, colons and hyphens and starts with a letter or digit. Use a unique, durable identity per source event in the target chat. Text is limited to 8,192 characters. A note may contain a link. No URL is fetched by this adapter.

* `queued` confirms a newly committed admission. `existing` confirms an exact prior admission. Neither result confirms that a phone displayed the message.
* After a lost acknowledgement, make the same call with the same authenticated destination, original ID and exact text and set `existing_only=True`. An unknown identity refuses the check without writing. A conflicting body cannot replace an earlier message.
* Hermes drains the request in queue order. A local private note always becomes a single stored internal notification, even with an attached viewer. It consumes no inference turn. The request does not use a scheduler identity, recipient address, model selection or tool arguments.
* The text lives in the original Hermes conversation and participates in its usual transcript access, retention and subsequent model context. This feature adds no end-to-end encryption or narrower access policy to an existing conversation. Use only a private owner conversation.

## How the phone receives it

Over an authenticated HTTPS-backed gateway the app checks `session-transcript-v1`, `session-delivery-identity-v1` and `session-private-notes-v1`. It requests `include_delivery_identity` and `include_private_notes` on `session.transcript`. Normal owner authorization and the local owner check precede the private identity projection. The extra flag is optional. Old readers can see normal conversation text under existing session permissions, without the new delivery kind.

Only an eligible stored internal notification can carry `delivery.kind = private` and an opaque SHA-256 delivery ID. The ID is bound to the profile, session and native admission. Foreground and catch-up reads use the same ID. The Android inbox tracks notices and the seen state on this device. Other clients can recover the same transcript and identity. A phone's read marker does not change the host's entire session watermark. No image, audio or video attachment is authorized by a private text delivery.

## Repeat the isolated checks

Use a disposable copy of the maintained Hermes 0.23.6 candidate with the scheduled identity and media extensions. Verify each original file against [the manifest](../../scripts/native/hermes-0.23.6-private-notes.preimages.json). A null preimage means the new module must be absent. Apply [the patch](../../scripts/native/hermes-0.23.6-private-notes.patch) in that staging copy, then compare all seven outputs to the recorded hashes. If combining with another overlay, review and regenerate the shared runtime description and contract mirrors against that exact combined source.

With the isolated candidate importable, private disposable homes, test dependencies and external I/O disabled, run pytest with the [private-note fixture](../../scripts/native/hermes_0236_private_notes_fixture.py), `tests/gateway/test_scheduled_delivery_identity.py` and `tests/gateway/test_session_completion_media.py`. Use the asyncio plugin, disable plugin auto-loading and unrelated conftest files, and put the pytest base directory under the designated scratch root.

On 14 December 2026 all ten isolated tests passed across these three files. They covered duplicate concurrent admission, conflicting text, existing-only recovery, changed owners and profiles, malformed input, reconnect, unchanged scheduled compatibility and zero model turns for a private message. There has been no live deployment or phone delivery proof of this overlay.

Before rollout, review and bind the actual trusted producer. Before rollback, stop that producer, drain and reconcile all private-note admissions, and verify no pending rows remain. A pre-overlay consumer cannot interpret the new producer as a note and might process outstanding rows as model turns.
