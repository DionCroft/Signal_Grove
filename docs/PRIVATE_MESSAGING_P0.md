# Private messaging with Hermes and Kat

**29 December 2026.** This is the beta.20 messaging record. The [current plan](BROWSER_BUILD_PLAN.md) focuses on the gateway browser and phone-local models. The [deployment comparison](HERMES_MOBILE_COMPATIBILITY.md) explains why earlier host checks do not prove current phone access.

**16 December 2026 · [Signal Grove beta.20](releases/1.1.0-beta.20.md) · Experimental messaging preview**

See the [remaining work](P0_IMPLEMENTATION_PLAN.md#remaining-work-after-beta20) and [Xiaomi results](VALIDATION.md#live-test-chat-and-private-sign-in). The checklist below tracks live acceptance.

The full app now includes the Messenger conversation view. Existing chats use the same private Hermes Webapp and profile. The available actions depend on server support. Verify delivery, media and approvals on your own server before relying on them as your only communication channel.

**Reconnecting in beta.20.** If you see **Open this chat**, check the destination again after a disconnect. Automatic reconnection is available only when Hermes advertises the exact-session extension and the chat identity matches. It requires a saved position in the same conversation. A failed check leaves the chat for review. A recovered draft still requires a tap to send.

## Worker-independent messaging

**Worker combinations tested in isolation · live check open.** With the private connection and Hermes host available, the phone should be able to talk in the original chat regardless of which project computer is awake. Keep the same profile, session, history and project owner. A request to read a local file or operate an application still needs its assigned worker. Explain which operation is waiting and allow the conversation to continue. Never move the work to another computer or replay it on reconnect.

Ordinary text already reaches the Pi directly. On a host without the dispatcher changes, an active project goal can still turn a message into a worker request. A missing specialist model can require the primary computer to start it. An unresolved execution receipt can block later messages. An active Desktop writer can prevent live attachment. Keep the draft and respect the current writer until a safe handoff is confirmed.

Before relying on this workflow, verify a live test conversation for **each** project owner in all four combinations of worker availability. Reopen after a connection loss and check that one send produces one saved user message, one reply and one receipt. Repeat during an active goal, after an interrupted worker request and across a Desktop handoff. Preserve the original receipt and confirm no work starts when either computer returns. See [results and limits](VALIDATION.md#worker-availability).

## Use Messenger in the main app

1. In **Signal Grove**, open **Home → Messenger** below **New conversation**. The Chat header also has a shortcut. Keep a separate experimental installation if you still need its saved data. Android does not move logins or drafts between these packages.
2. If Signal Grove is already connected, use its saved profile. Otherwise enter your private HTTPS Hermes API address and key. Save and test the connection. For shared chats, sign in to the private Hermes Webapp and select the profile that owns the chat. The API key and Webapp login are separate.
3. Open **Conversations**, search for the existing chat, check the session, host and profile and choose **Open and reconnect this chat while I stay here**. **Live in Hermes** with a message field confirms an editable attachment. If Desktop owns the session, finish any active work and close the desktop conversation before attaching. Read-only history never starts a replacement conversation.
4. If saved chats appear but the private connection is offline, open Tailscale, check the connection, return and refresh. Messenger offers **Check connection in Tailscale** for recognized private DNS addresses. It opens the app without passing any connection or message data. The Xiaomi has needed this even with a connected VPN indicator.
5. If delivery becomes uncertain, use **Check delivery** in the same conversation. Read the original receipt and latest history before deciding whether another message is necessary. A connection error alone cannot establish whether a request executed.
6. For a supported shared chat, choose a file, photo or recording and review the actual destination and selected items. Sending needs a separate action. Until the server advertises the upload capability, use supported text or links. A new API chat has a different attachment path for images and reviewed text. Do not assume it accepts binary uploads.
7. **Alerts and approvals** controls monitoring. Enable Android notifications, choose the relevant chat and explicitly start each intended monitor. Check health after a restart. Muting and quiet hours apply on this phone. An alert never authorizes an operation. Review the exact pending request after unlock.

## Ask for another answer

In the Messenger view, tap **Regenerate reply** under a saved text message you sent. Read the full follow-up, then choose **Ask again** to send it or **Cancel** to leave the chat unchanged. The button works in writable API conversations and live shared chats, including search results from the latest loaded page.

Hermes receives a new text message in the current conversation. It quotes the earlier question and asks for a fresh answer in the original language. The old reply stays in history. No files accompany the new prompt. Hermes can still invoke tools. Review any active goal and use **Check delivery** first if earlier work might still be running.

If the button is absent, finish your draft or attachment review, return to the latest page, and check for a pending request or approval. A chat opened during execution may need reopening after completion. Commands, incomplete previews and messages with attachments are excluded.

## Which model answers a message?

For an **existing Hermes conversation** opened with **Continue in Hermes**, the shared chat sends your message with its conversation ID and a unique submission ID. Hermes chooses the model on the server. The phone can stay in the same conversation when the server changes its automatic selection. An explicit session choice can take precedence.

For a **new API turn** in the full app, **Automatic** checks the server’s runtime status and model options when supported. It needs one recently verified serving model that the provider lists as available. A saved default or an entry in a model list alone cannot establish readiness. If the session is locked to another model, resolve the conflict before sending.

On a host with automatic routing, check that the serving profile is registered for the task. A model suitable for chat might lack permission for project execution. If a message stalls, check its delivery receipt and refresh the original conversation before deciding whether to ask again. A generic dispatcher error alone cannot establish the cause or whether earlier work ran.

### Classic Chat and Messenger

Classic Chat keeps the original controls. Use the conversation bubbles to open Messenger. Finish any unsent classic Chat draft first. To regenerate an eligible reply, open the relevant conversation in Messenger and review the proposed follow-up there. Back returns to the previous screen.

## Experimental development history and outstanding server checks

The [implementation plan](P0_IMPLEMENTATION_PLAN.md) tracks scoped emulator work. The [validation log](VALIDATION.md#p0-messaging-implementation) separates synthetic results, known failures and open release checks. Earlier percentage estimates described a different scope. The beta.20 app includes client changes. Optional server patches still require separate deployment.

| Workflow | Development branch | Evidence still needed |
| --- | --- | --- |
| Conversations | Start in Messages, search, quote, archive and continue an existing conversation. Reconcile a lost acknowledgement before another send. | Real two-client writer handoff and inference loss while a shared chat is active. |
| Sending | Review images, camera captures, recordings and files. Use a new or existing private file chat on a compatible host. Pick smaller photos or a reduced file budget. | Test actual host processing for each format. The API-only image path has narrower support. |
| Receiving | Review captionless attachments, zoom, play, keep a private copy, export a document or delete a retained copy. Interrupted transfers verify the file identity and digest. | Live generated media and project output through the deployed gateway. |
| Inbox | Catch up on subscribed chats in the foreground, reconcile overlapping pages and share confirmed read receipts. | Connect the real producers and verify closed-app delivery. |
| Decisions | Check the exact alert on the current screen and reuse the attached chat when possible. Recover the original decision and execution receipts separately. | Real worker, private network changes and locked-phone approval checks. |
| Voice | [Review a transcript](contracts/2026-12-15-phone-voice-notes.md), send text or audio or both, and control playback. Server voice and phone read-aloud remain distinct. | Actual p239 delivery, Xiaomi microphone, routing and listening tests. |
| Request activity | Follow confirmed steps and elapsed time across viewers. A separate heartbeat distinguishes delayed pickup from interrupted work. | A live long read and recovered worker with one final answer. |
| Privacy | HTTPS, protected credentials, account checks, generic alerts and encrypted retained media. | Physical storage and upgrade checks. Review local access limits below. |

Offline AI improvements and stable release work remain deferred. The existing local features stay in the full app. No new P1 or stable release acceptance is claimed here.

## What the evidence covers

- The [Xiaomi baseline](VALIDATION.md) includes a single phone prompt, one matching reply and one terminal receipt in the original test conversation. The later desktop-chat handoff was read-only verification. No test message was injected into a personal conversation.
- [Build 134 and isolated gateway results](contracts/2026-12-14-private-messaging-verification.json) separate Android, clean Windows composition and ARM64 checks. The Windows candidate passed 67 tests. The Pi candidate preserved two maintained-source changes, checked 32 prior files and ten required absences, and passed eight checks in a separate, network-disabled process. Its handler checked exact bytes without invoking a model. A real Pi, real phone and a test double at the model boundary establish different things.
- [Private notes](contracts/2026-12-14-private-note-candidate.md), [read receipts](contracts/2026-12-14-owner-delivery-reads.md), [file transfer](contracts/2026-12-14-private-files-candidate.md) and [incoming documents](contracts/2026-12-14-private-documents.md) describe the individual contracts. Apply the reviewed combined version only after confirming its preimages against the intended runtime.
- Attachment review accepts up to three items, 24 MiB combined, with limits of 8 MiB per image and 16 MiB per other file. The receiver checks content, identity and digest. Reviewed documents can be kept privately or removed. Saving a local copy never deletes the host original. A transport test cannot establish that a model can decode or understand a file.

## Who can see the content

The phone, the authenticated Hermes host, the selected inference service and authorized processing tools can see material sent to them. Operators with relevant host or data access can also see it. Trusted producers must bind the owner, source event and target chat before admitting any message. The app does not depend on Discord for the private path.

Keystore-backed credential protection and encrypted retained media do not encrypt the entire local Room database. A person or process with sufficient access to the unlocked app or its private database may read saved conversations. A recipient app can retain a copy after the owner explicitly shares an item. There is no claim of end-to-end encryption.

## Next live decision

The isolated candidate spans 94 distinct files across two layers. The saved historical snapshot establishes a known prior hash for only 19. See the [deployment comparison](VALIDATION.md#private-messaging-expansion).

The earlier approval covered isolated staging and testing on the previous host only. Leave the active gateway and its users in place. Before requesting a live change, compare the exact deployed generation with the candidate, preserve host-specific routing and authentication, review grants and database compatibility, verify a recoverable encrypted backup, identify the rollback generation and agree on an idle maintenance window. No restart or capability change is authorized by this document.

After a separately approved activation, verify private routes, authenticated and unauthenticated access, profile boundaries, negotiated extensions and existing text chat first. Stop if an identity, capability or receipt is uncertain. On failure, reconcile new admissions before changing generations. Preserve newer data and check the original routes and outstanding receipts again. Never restore an older database over live messages or repeat an uncertain operation.

## Physical acceptance

Use dedicated owner test conversations and harmless fixtures. Keep chat content, host addresses, tokens and identifiable receipts out of published evidence. Recheck previous passes against the eventual signed candidate.

| Xiaomi and live Hermes requirement | Current evidence |
| --- | --- |
| Signed main app upgrade | [Xiaomi beta.17 to beta.20](VALIDATION.md#beta20-on-xiaomi) passed in place with the original key. |
| Message the same chat with either or both workers off | Ordinary text passed in isolation. Full phone acceptance and blocked cases remain open. |
| Continue an existing conversation | [Signed beta.20](VALIDATION.md#live-test-chat-and-private-sign-in) exchanged a single test prompt and exact reply on the original thread. Cold reopening retained both. |
| Send and receive text and links | Text proven. Bidirectional link acceptance remains open. |
| Send images, documents, audio and video | The signed phone build reported these uploads unavailable in the live test chat. Isolated transport evidence only. |
| Receive and open all four media groups | Partial client support. Document viewing and physical delivery remain open. |
| Receive a Hermes-initiated message | The live test chat reported no private inbox. Real delivery remains open. |
| Receive a playable Kat voice note | No live p239 proof. |
| Receive a private locked notification | No locked Xiaomi proof for this install. |
| Allow once and deny harmless requests | Both real decisions and exact outcomes remain open. |
| Observe tool and project activity | Verify elapsed time and last confirmed progress before and after a stall. |
| Recover missed messages in order | Isolated replay proven. Repeat with real missed deliveries. |
| Switch between Wi-Fi and mobile data | The Wi-Fi-only interruption needed manual VPN recovery. Cellular data was disabled. Full transition remains open. |
| Recover after app and device restarts | The completed turn survived a cold process restart. Verify loss during a pending turn, unread restoration and monitoring across reboot. |
| Retain the exact chat, profile and workspace | Chat and profile verified. Check the worker and authoritative working copy against the live receipt. |
| Operate without Discord | Original text path verified. Repeat across all delivery types. |
| Avoid duplicate deliveries and executions | Individual text and isolated transfer results only. Verify failures, decisions and scheduled occurrence recovery end to end. |

Beta.20 is an experimental preview. Complete the live checks before relying on it as the only channel. Keep the standalone Messenger experiment off the public updater.
