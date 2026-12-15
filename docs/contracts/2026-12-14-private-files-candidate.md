# Private files in an existing Hermes conversation

This is a development candidate for the staged Hermes 0.23.6 owner runtime. The live Pi did not advertise these methods during the 14 December 2026 capability check. The public [Hermes API reference](https://hermesagent.com/docs/user-guide/features/api-server) covers the HTTP client. The opted-in Webapp extension below uses the authenticated session gateway and its native admission ledger.

## Start a shared file chat

On the P0 branch, start a blank chat in Messages, open the attachment menu, then choose **New chat for files and voice**. Check the private Webapp address, owner and profile. **Create empty chat** can run configured host hooks and briefly opens a viewer. No draft, file or message is submitted. An existing API conversation keeps its original attachment options.

The app checks the signed-in home and runtime, an authenticated HTTPS gateway, `local-cli-create-v1`, admission, replay, transcript and file capabilities. Both `gui` and the exact create parameters must be advertised. A live list read with limit one checks read access before review and again before the one-shot creation. Only the count matters here. Empty results are valid. The request sends `source=gui` and a fresh `request_id`. It omits the title because Hermes can use one to reopen an older session. Profile defaults apply.

The receipt must name one empty, idle local session in the reviewed authority. Only that exact ID in the selected API’s first 50 sessions can open the conversation. If it is missing, refresh Conversations and check the original profile. An empty GUI session may appear only in the live gateway inventory. The viewer still needs a separate opening review before file selection and Send. An uncertain creation stays in management receipts. Check the host before clearing the local hold. A refused initial viewer can follow a committed creation.

The [isolated creation fixture](../../scripts/native/hermes_0236_create_file_chat_fixture.py) extends the existing private-files fixture. Run it with the composed 0.23.6 candidate, temporary home, explicit isolated persistence and disabled external I/O. The three synthetic checks covered exact creation, HTTP bearer listing, separate live selection and first attachment admission, plus refusal and partial-success cases. The handler returned a simulated result. Model processing, live Webapp policy and real device access remain open.

## Android transport check

On 15 December, the Android 8 and Android 17 emulators each reached the isolated 0.23.6 candidate using a separate synthetic account. An instrumented debug build from `7d13143` trusted a short-lived test issuer only for loopback in that scratch build. The app's production trust settings and both Android trust stores were unchanged. The guests had no default network. Two temporary loopback routes carried HTTPS and secure WebSockets to the fixture. Unsigned identity, history, capability and ticket requests were refused.

1. Perform native PKCE sign-in, check profile and runtime identity, and read capabilities with the separate bearer client. Use fresh single-use tickets for gateway connections.
2. Create one empty GUI chat. Confirm its exact ID in API history, verify how the empty conversation is listed and review it on a separate live connection.
3. Transfer one captionless synthetic text file. Require its exact byte count and SHA-256 at the handler. Poll the original receipt and read the two stored messages from an independent authenticated connection.
4. Compare the client proof with server state. Both successful trials saw one create, one resume, one write, one submission, one handler invocation, two receipt reads, one completed admission and one matching transcript. All three host listeners closed and the temporary routes were removed.

An earlier Android 8 trial reached completion before the test server rejected a transcript read on the independent socket. An immutable database inspection found one completed admission, one user row and one matching reply. That submission was never repeated. The fixture now permits one separate read on the exact session after completion. A fresh isolated run passed. An earlier test-browser redirect failure had produced zero submissions.

The transport check used Android repositories and a simulated browser and handler. It does not establish UI navigation, model comprehension, mixed media processing, signed production behavior or live deployment. The loopback driver and disposable certificates are outside the repository. Use the tracked native fixture above for repeatable server checks.

## Transfer and admission

1. A verified HTTPS gateway advertises `session-private-files-v1`. A local direct chat must already have an authenticated viewer. The owner needs read and submit privileges. An account, profile, session, instance or epoch change invalidates the upload scope.
2. Android reviews the input, then sends ranges through `prompt.files.write`. The gateway checks the name, format, position and digest. It keeps at most 128 staged parts and 48 MiB of staged bytes in memory per process. Each attachment has a 15-minute idle expiry. Android can request the same ranges by selecting the same files in the same order and confirming again before admission. Changing the files produces new identities.
3. The client checks the exact session, file ID, verified byte offset and final SHA-256. Cancellation stops before prompt admission. The server expires partial uploads. Loss of the gateway process discards them. No partial transfer is a message.
4. A single `prompt.files.submit` associates the verified manifest with the current conversation and the existing durable submission ID. Only the gateway can build the internal attachment object. Native Hermes captures and checks the bytes, adds them to its normal admission and releases them under its normal retention rules. The selected model or permitted tools still determine how the content can be understood.
5. A dropped acknowledgement after the prompt claim goes through the original receipt lookup. Never resend an uncertain prompt to recover progress. No client file path, credential or binary content is written into the Android operation ledger.

The protocol allows three items totalling at most 24 MiB. Each image is limited to 8 MiB and each other file to 16 MiB. The existing Hermes inbound limit can be lower. It accepts supported image, audio, video, PDF, modern office and text formats. Names are sanitized. Gateway checks cover format signatures and integrity, they cannot establish that a document is harmless. No viewer automatically opens a file. Message content and admitted attachments are readable on the private Hermes host. This does not provide end-to-end encryption.

## Reproduce in isolation

Start from the reviewed 0.23.6 scheduled-media candidate. Verify and apply the [private note](2026-12-14-private-note-candidate.md) and [delivery read](2026-12-14-owner-delivery-reads.md) layers in that order. Verify the [six preimages](../../scripts/native/hermes-0.23.6-private-files.preimages.json), apply the [file overlay](../../scripts/native/hermes-0.23.6-private-files.patch) to a separate copy and verify all six output hashes. A missing preimage in the manifest requires the corresponding new file to be absent.

With disposable homes, disabled external I/O and the isolated asyncio test plugin, run the [native file fixture](../../scripts/native/hermes_0236_private_files_fixture.py), the two preceding fixtures, and Hermes tests for scheduled delivery identity and completion media. The combined 16 tests passed on 14 December. They checked byte-for-byte delivery through an instrumented Hermes handler, a captionless multi-file admission, interruption, same-owner reconnect, receipt recovery, read-only and cross-session refusal, expiry and invalid input. The audio and video samples test transport with signature-bearing bytes. They do not test decoding or model comprehension.

Before any live rollout, compose the other maintained patches, regenerate the shared contracts and test the exact result. Confirm the protected backup, idle window and rollback generation with the owner. Stop new file submissions and drain or reconcile current admissions before rollback. These files do not activate a service or change the deployed gateway.
