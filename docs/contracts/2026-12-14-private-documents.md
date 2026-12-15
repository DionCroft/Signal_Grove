# Generated documents in a private Hermes chat

This Hermes 0.23.6 candidate lets an approved local scheduler deliver files to its exact owner conversation. A trusted producer supplies up to two immutable attachments through the existing `note_if_unviewed(..., completion_clips=...)` interface. The two slots include any pictures, audio or video in that delivery. The note and its bytes commit together. Documents become visible only after the originating admission succeeds.

## What the owner sees

Messenger requests `include_scheduled_documents` with `include_delivery_identity` only on a foreground, latest-order HTTPS transcript advertising `session-scheduled-documents-v1`. Older clients keep receiving the text. Background inbox checks never fetch documents.

**Review file** reads up to 128 KiB at a time through `session.document.read`. Each range requires current owner and profile authorization, the same visible note and matching opaque IDs. The phone checks the offsets, total length, content signature or text encoding, and SHA-256. The review shows the type, size and digest. **Keep on this phone** saves an encrypted app-private copy. **Remove saved copy** affects only this phone. Access to a kept copy still requires the authorized chat.

UTF-8 text, Markdown, CSV and JSON are limited to 1 MiB each. PDF, DOCX, XLSX, PPTX, ODT, ODS, ODP and ZIP project outputs are limited to 16 MiB each. The original 14 December phone candidate keeps documents in the app. It never renders, extracts, executes, exports or shares them. Format checks cannot certify a document as safe. The private host can read the original bytes. There is no arbitrary path lookup, public download URL or automatic collection of worker outputs.

## Optional document export in the P0 client

The Messenger thread adds a separate **Review document export** option for an already verified document. This change uses the existing read protocol. The private vault, notifications, and temporary media sharing provider still cannot hand a document to an external viewer. The file picker receives a generic suggested filename and a media type. Choose a new file. The destination may sync it outside the private network.

Returning from the Android picker never writes bytes. Reconnect to the original chat if necessary, then select **Verify again and export**. The review stays in memory for up to five minutes, bounded by the original sign-in and network route. The app requires the same authorized user, grant revision, chat owner, page, delivery, file identity and digest. It checks the transcript again, reads and verifies the bytes afresh, and checks the transcript again before writing. Changing profile, losing the review, or dismissing the action requires a new review.

Only a single empty Android document that reports its size and permits read/write access is supported. Signal Grove keeps no persistent URI grant. A cancelled or interrupted export may leave an empty or partial file. Check the destination before starting again. Exported files are unencrypted by Signal Grove and remain under the destination's control, including after app-private storage cleanup. Treat them as untrusted.

The 14 December native checks below predate this client option. A real picker round trip, interruption and permission-loss checks remain separate Android acceptance work.

## Verification and rollback

In an isolated copy apply [private notes](2026-12-14-private-note-candidate.md), [delivery reads](2026-12-14-owner-delivery-reads.md), [private files](2026-12-14-private-files-candidate.md), then [private documents](../../scripts/native/hermes-0.23.6-private-documents.patch). Check the [before and after hashes](../../scripts/native/hermes-0.23.6-private-documents.preimages.json) at the fourth step. Regenerate the TypeScript and OpenRPC contracts. Run the [document fixture](../../scripts/native/hermes_0236_private_documents_fixture.py) alongside the preceding fixtures and the upstream scheduled identity, image and completion media tests.

On 14 December 2026, all 23 isolated native tests passed. The document cases covered a two-file delivery, an interrupted read continued after reconnect and compaction, transcript removal, invalid formats, damaged bytes, wrong owner or session, and failed or stale admissions. A separate in-memory SQLite check applied the candidate schema twice over the previous schema and reapplied the old schema. Only the document table and its index were added. Integrity and foreign-key checks passed.

Live Pi deployment, an actual job producing these files and signed phone acceptance remain open. Before rollout, verify an encrypted backup and a rollback generation. To roll back, stop new document producers, let current jobs settle, restore the previous runtime and check that the document capability is absent and text history still loads. Preserve the additive `completion_note_documents` table and the backup. Reverting the runtime leaves previously delivered bytes on the host.

## Android acceptance

Run the three `CanonicalViewerUiTest` methods whose names begin with `messengerDocument` on the main debug build. The controlled provider supplies a fresh, single-file grant. Tests cover returning while detached, review of the same session, rapid duplicate confirmation, a stale login revision and withdrawal of the destination grant. They check read counts, byte disposal, destination writes and exact content.

For a separate system-picker check use a disposable Android emulator with an empty Downloads destination. Run `messengerDocumentPickerRequiresExactReattachmentAndOneExplicitExport` with the additional AndroidJUnitRunner argument `-e systemDocumentPicker downloads`. In Android’s picker choose Downloads, keep `Signal-Grove.txt` and press Save once. The fixture confirms the subsequent in-app review on the synthetic message. Compare the saved bytes with UTF-8 `Synthetic export • line one\nline two\n` using LF line endings. If the test stops, inspect the destination first. It may be empty or partial.
