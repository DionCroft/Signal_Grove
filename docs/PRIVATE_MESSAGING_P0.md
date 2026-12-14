# Private messaging with Hermes and Kat

**14 December 2026 · Experimental Messenger · P0 in progress**

The goal is to replace Discord for private, two-way communication. The Xiaomi can reopen the original desktop conversation through the private Hermes Webapp. The installed server still lacks the new private inbox, attachment, activity and voice extensions. Keep the current communication channel available during testing.

## Worker-independent messaging

**First P0 requirement · open.** With the private connection and Hermes host available, the phone should be able to talk in the original chat regardless of which project computer is awake. Keep the same profile, session, history and project owner. A request to read a local file or operate an application still needs its assigned worker. Explain which operation is waiting and allow the conversation to continue. Never move the work to another computer or replay it on reconnect.

Ordinary text already reaches the Pi directly. An active project goal can still turn a message into a worker request. A missing specialist model can require the primary computer to start it. An unresolved execution receipt can block later messages. An active Desktop writer can prevent live attachment. Keep the draft and respect the current writer until a safe handoff is confirmed.

Before advancing other P0 work, verify a test conversation for **each** project owner in all four combinations of worker availability. Reopen after a connection loss and check that one send produces one saved user message, one reply and one receipt. Repeat during an active goal, after an interrupted worker request and across a Desktop handoff. Preserve the original receipt and confirm no work starts when either computer returns. See [results and limits](VALIDATION.md#worker-availability).

## Use the trial

1. Open **Signal Grove Messenger**. The private package installs beside Signal Grove. Keep both apps and their data. The original beta.18 app has the phone-local models and Kokoro controls.
2. In **Settings**, use your private HTTPS Hermes API address and key. Save and test the connection. For shared chats, sign in to the Hermes Webapp on the same trusted network and select the profile that owns the chat. The API key and Webapp login are separate.
3. Open **Conversations**, search for the existing chat, check the session, host and profile and choose **Open and reconnect this chat while I stay here**. **Live in Hermes** with a message field confirms an editable attachment. If Desktop owns the session, finish any active work and close the desktop conversation before attaching. Read-only history never starts a replacement conversation.
4. If saved chats appear but the private connection is offline, open Tailscale, check the connection, return and refresh. Build 136 offers **Check connection in Tailscale** for recognized private DNS addresses. It opens the app without passing any connection or message data. The Xiaomi has needed this even with a connected VPN indicator.
5. If delivery becomes uncertain, use **Check delivery** in the same conversation. Read the original receipt and latest history before deciding whether another message is necessary. A connection error alone cannot establish whether a request executed.
6. For a supported shared chat, choose a file, photo or recording and review the actual destination and selected items. Sending needs a separate action. Until the server advertises the upload capability, use supported text or links. A new API chat has a different attachment path for images and reviewed text. Do not assume it accepts binary uploads.
7. **Alerts and approvals** controls monitoring. Enable Android notifications, choose the relevant chat and explicitly start each intended monitor. Check health after a restart. Muting and quiet hours apply on this phone. An alert never authorizes an operation. Review the exact pending request after unlock.

## Ask for another answer

In Messenger 137, tap **Regenerate reply** under a saved text message you sent. Read the full follow-up, then choose **Ask again** to send it or **Cancel** to leave the chat unchanged. The button works in writable API conversations and live shared chats, including search results from the latest loaded page.

Hermes receives a new text message in the current conversation. It quotes the earlier question and asks for a fresh answer in the original language. The old reply stays in history. No files accompany the new prompt. Hermes can still invoke tools. Review any active goal and use **Check delivery** first if earlier work might still be running.

If the button is absent, finish your draft or attachment review, return to the latest page, and check for a pending request or approval. A chat opened during execution may need reopening after completion. Commands, incomplete previews and messages with attachments are excluded.

## Which model answers a message?

For an **existing Hermes conversation** opened with **Continue in Hermes**, the shared chat sends your message with its conversation ID and a unique submission ID. Hermes chooses the model on the server. The phone can stay in the same conversation when the server changes its automatic selection. An explicit session choice can take precedence.

For a **new API turn** in the full app, **Automatic** checks the server’s runtime status and model options when supported. It needs one recently verified serving model that the provider lists as available. A saved default or an entry in a model list alone cannot establish readiness. If the session is locked to another model, resolve the conflict before sending.

On a host with automatic routing, check that the serving profile is registered for the task. A model suitable for chat might lack permission for project execution. If a message stalls, check its delivery receipt and refresh the original conversation before deciding whether to ask again. A generic dispatcher error alone cannot establish the cause or whether earlier work ran.

### Bringing Messenger controls into the full app

The full app already has shared-chat submission, receipts and approval handling. A server-side routing correction can benefit both clients. The following steps are planned for the full app.

1. Reuse Messenger’s exact conversation checks for history imports, streamed replies and receipt recovery. Reject changes of account, profile or session during a send.
2. Add the reviewed **Regenerate reply** action to eligible text messages in both the API and shared chat views. Keep the original reply and the existing restrictions for pending work, approvals and attachments.
3. Test an upgrade with saved connections and offline chats, then verify one submission, one matching reply, reconnect without replay and safe recovery from a conflicting model lock. Keep the existing app identity and signing key.

## Progress and evidence

These percentages are engineering estimates of implementation coverage. The eight areas have equal weight in the approximate **60% P0 implementation** estimate. They are independent of release acceptance. Physical verification still requires every row in the checklist below.

| Area | Estimate | Available in the branch or isolated runtime | Main gap |
| --- | ---: | --- | --- |
| P0.1 Conversations | 85% | Unified list, original history, scoped drafts, local pins and archive, search, copy, quote, delivery checks and reconnect | Live multi-client and extended interruption testing |
| P0.2 Two-way media | 65% | Camera, picker, recording, Android shares, reviewed uploads, range recovery, authenticated media, playback and private copies | Native files in new chats, live model processing, configurable compression and document viewing or export |
| P0.3 Agent inbox | 65% | Trusted note producer, scheduled delivery, ordered identities, unread counts, exact read receipts and catch-up | Configure real producers and confirm closed-app delivery across devices |
| P0.4 Alerts and decisions | 55% | Explicit foreground monitors, private notifications, quiet hours, mute, scoped decisions | Lock-screen and reboot recovery, clarification, expiry, worker attribution and execution receipts |
| P0.5 Voice | 40% | Phone recording, media playback, gated host voice support and separate local read-aloud in the full app | Real p239 delivery, transcripts, routing and playback controls on the phone |
| P0.6 Request activity | 70% | Request state, elapsed time, confirmed steps, stale and recovered states, ordered events and replay | Prove a real long read, delayed gateway and interrupted worker through completion |
| P0.7 Live integration | 40% | Authenticated text path, model status, workspace and schedule controls, isolated combined server checks | Reviewed live deployment, approved job, exact workspace and recovered execution receipt |
| P0.8 Privacy | 60% | HTTPS, protected credentials, access checks, hidden notification content, explicit external sharing and encrypted kept media | Local database protection, retention, biometric lock and independent privacy review |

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

The current approval covers isolated staging and testing only. Leave the active gateway and its users in place. Before requesting a live change, compare the exact deployed generation with the candidate, preserve host-specific routing and authentication, review grants and database compatibility, verify a recoverable encrypted backup, identify the rollback generation and agree on an idle maintenance window. No restart or capability change is authorized by this document.

After a separately approved activation, verify private routes, authenticated and unauthenticated access, profile boundaries, negotiated extensions and existing text chat first. Stop if an identity, capability or receipt is uncertain. On failure, reconcile new admissions before changing generations. Preserve newer data and check the original routes and outstanding receipts again. Never restore an older database over live messages or repeat an uncertain operation.

## Physical acceptance

Use dedicated owner test conversations and harmless fixtures. Keep chat content, host addresses, tokens and identifiable receipts out of published evidence. Recheck previous passes against the eventual signed candidate.

| Xiaomi and live Hermes requirement | Current evidence |
| --- | --- |
| Message the same chat with either or both workers off | Ordinary text passed in isolation. Full phone acceptance and blocked cases remain open. |
| Continue an existing conversation | Proven on prior and current private builds. Original test conversation exchanged text. The selected personal chat was opened without sending. |
| Send and receive text and links | Text proven. Bidirectional link acceptance remains open. |
| Send images, documents, audio and video | Client and isolated transport tests only. Verify actual processing in the same chat. |
| Receive and open all four media groups | Partial client support. Document viewing and physical delivery remain open. |
| Receive a Hermes-initiated message | Isolated producer only. Real event delivery pending. |
| Receive a playable Kat voice note | No live p239 proof. |
| Receive a private locked notification | No locked Xiaomi proof for this install. |
| Allow once and deny harmless requests | Both real decisions and exact outcomes remain open. |
| Observe tool and project activity | Verify elapsed time and last confirmed progress before and after a stall. |
| Recover missed messages in order | Isolated replay proven. Repeat with real missed deliveries. |
| Switch between Wi-Fi and mobile data | Private route required foreground help. Full transition remains open. |
| Recover after app and device restarts | Draft and in-place reconnect evidence only. Check monitoring and unread restoration after reboot. |
| Retain the exact chat, profile and workspace | Chat and profile verified. Check the worker and authoritative working copy against the live receipt. |
| Operate without Discord | Original text path verified. Repeat across all delivery types. |
| Avoid duplicate deliveries and executions | Individual text and isolated transfer results only. Verify failures, decisions and scheduled occurrence recovery end to end. |

Publish a signed messaging preview only after these checks pass. Keep the experiment off the public updater until then.
