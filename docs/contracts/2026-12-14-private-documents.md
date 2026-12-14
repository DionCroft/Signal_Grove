# Generated documents in a private Hermes chat

This Hermes 0.23.6 candidate lets an approved local scheduler deliver files to its exact owner conversation. A trusted producer supplies up to two immutable attachments through the existing `note_if_unviewed(..., completion_clips=...)` interface. The two slots include any pictures, audio or video in that delivery. The note and its bytes commit together. Documents become visible only after the originating admission succeeds.

## What the owner sees

Messenger requests `include_scheduled_documents` with `include_delivery_identity` only on a foreground, latest-order HTTPS transcript advertising `session-scheduled-documents-v1`. Older clients keep receiving the text. Background inbox checks never fetch documents.

**Review file** reads up to 128 KiB at a time through `session.document.read`. Each range requires current owner and profile authorization, the same visible note and matching opaque IDs. The phone checks the offsets, total length, content signature or text encoding, and SHA-256. The review shows the type, size and digest. **Keep on this phone** saves an encrypted app-private copy. **Remove saved copy** affects only this phone. Access to a kept copy still requires the authorized chat.

UTF-8 text, Markdown, CSV and JSON are limited to 1 MiB each. PDF, DOCX, XLSX, PPTX, ODT, ODS, ODP and ZIP project outputs are limited to 16 MiB each. The phone never renders, extracts, executes, exports or shares these files. Format checks cannot certify a document as safe. The private host can read the original bytes. There is no arbitrary path lookup, public download URL or automatic collection of worker outputs.

## Verification and rollback

In an isolated copy apply [private notes](2026-12-14-private-note-candidate.md), [delivery reads](2026-12-14-owner-delivery-reads.md), [private files](2026-12-14-private-files-candidate.md), then [private documents](../../scripts/native/hermes-0.23.6-private-documents.patch). Check the [before and after hashes](../../scripts/native/hermes-0.23.6-private-documents.preimages.json) at the fourth step. Regenerate the TypeScript and OpenRPC contracts. Run the [document fixture](../../scripts/native/hermes_0236_private_documents_fixture.py) alongside the preceding fixtures and the upstream scheduled identity, image and completion media tests.

On 14 December 2026, all 23 isolated native tests passed. The document cases covered a two-file delivery, an interrupted read continued after reconnect and compaction, transcript removal, invalid formats, damaged bytes, wrong owner or session, and failed or stale admissions. A separate in-memory SQLite check applied the candidate schema twice over the previous schema and reapplied the old schema. Only the document table and its index were added. Integrity and foreign-key checks passed.

Live Pi deployment, an actual job producing these files and signed phone acceptance remain open. Before rollout, verify an encrypted backup and a rollback generation. To roll back, stop new document producers, let current jobs settle, restore the previous runtime and check that the document capability is absent and text history still loads. Preserve the additive `completion_note_documents` table and the backup. Reverting the runtime leaves previously delivered bytes on the host.
