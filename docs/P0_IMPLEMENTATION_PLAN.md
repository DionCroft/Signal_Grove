# P0 implementation plan · Private messaging in Signal Grove

**Planning update · 29 December 2026.** The [browser and on-device build plan](BROWSER_BUILD_PLAN.md) now sets the development order. This document preserves beta.20 coverage and unverified messaging requirements. The Pi-specific steps below describe the previous deployment. Do not activate those patches on the unified gateway. Compare the [current interfaces](HERMES_MOBILE_COMPATIBILITY.md) before considering a new rollout.

**16 December 2026 · [Beta.20 experimental preview](releases/1.1.0-beta.20.md) · [Current goal](P0_NEXT_GOAL.md)**

**Outcome.** Continue the same Hermes conversation when either or both project computers are asleep. Let Kat initiate messages, exchange files and voice notes, show live progress and request decisions directly in Signal Grove. Preserve the existing offline experience. A user should be able to complete these workflows without Discord.

[Emulator results](VALIDATION.md#p0-emulator-baseline) · [Feature inventory and live checklist](PRIVATE_MESSAGING_P0.md) · [Project goal](GOAL.md)

## Development checkpoint · 15 December

**18 of 18 tasks passed their isolated implementation checks.** Both local emulators and [GitHub Actions](https://github.com/DionCroft/Signal_Grove/actions/runs/49624872013) passed all 2,895 standard cases at `02b909b`. [Xiaomi testing](VALIDATION.md#beta20-on-xiaomi) started with a signed beta.17 to beta.20 upgrade. A tick records isolated evidence. [Beta.20 is available](VALIDATION.md#beta20-public-preview). The [live checklist](#live-acceptance-when-available) still applies.

| Group | Working in isolation | Remaining proof |
| --- | --- | --- |
| 1 | One prompt and receipt after process loss, held draft and reviewed writer transfer, both owners in four simulated worker states, unavailable API model and reviewed failed text | Real writer release, inference loss on a shared session and live worker routing |
| 2 | Connected launch, classic and on-device routes, compact trilingual share, account isolation, mixed file review, pins, quotes, archive and profile isolation for file and notification intents across process loss | Live intent routing and final compact regression on signed builds |
| 3 | Host producer functions, idle gateway delivery, paired inbox and paired activity replay, delayed pickup, recovery, confirmed writing and saving, reviewed voice progress and optional endpoint, model and page facts | Supervised producers, live file read, writing and p239 delivery with actual model observations |
| 4 | Account-bound camera and picker, model limitations by file type, rejected-batch warnings, offline transcription, size options, zoom, grant loss, verified Downloads export, encrypted retention and deletion, playback controls, editable voice transcript, cancelled transfer reselection and one new file chat over authenticated emulator TLS | Live transfers, actual model comprehension, physical microphone and p239 delivery |
| 5 | Foreground catch-up, partial scan reporting and rotation, Swipe and retap, sign-in revocation, blocked channel recovery, paired restarts, exact in-place decision review and alert withdrawal, simulated project approval and receipt, single-question review, workspace and scheduler receipt simulation | Live worker scope, Xiaomi background delivery, network changes and physical reboot |
| 6 | Room upgrades and privacy review, debug updater, two pinned comparisons, paused queues, profile-bound OAuth, all 2,895 local standard cases, private signed Demo upgrade on both APIs and fixture updater selection | Review remaining upstream changes, finish phone and live tests and publish after acceptance |

## Remaining work after beta.20

Use the [Xiaomi results](VALIDATION.md#live-test-chat-and-private-sign-in) as historical evidence for the prior endpoint. Keep each box open until its live evidence is recorded. Never repeat the completed physical prompt. Use fresh, distinct test requests for new cases.

- [ ] **1. Fix phone reliability first.** Complete browser sign-in with the app in the background. On Wi-Fi or VPN loss, show the real connection state, retain the draft and recover the original chat when reachable. Bring the latest reply into view or offer a jump to it without disrupting someone reading older messages. Kill the process during an unacknowledged send. Recover the original request and receipt with one prompt and one answer, or show the uncertain outcome without sending again.
- [ ] **2. Verify continuity.** Use two phones and Desktop to check the same account, chat ID, writer handoff and workspace. Test both owners in all four worker availability states, including an active project goal. Record the actual serving model. Keep chat available when worker actions must wait. Prove no duplicate dispatch after a worker returns.
- [ ] **3. Enable the private inbox and activity safely.** Follow the [deployment decision](PRIVATE_MESSAGING_P0.md#next-live-decision) and obtain separate authorization. Verify profile boundaries and ordinary text first. Test unsolicited delivery, ordered unread recovery and the same live activity on both devices. Distinguish delayed gateway pickup from a stalled worker and show recovery. One long read must reach its final answer without another prompt.
- [ ] **4. Prove two-way media.** Test shared links, camera images, files, audio and video in new and existing conversations. Check real comprehension, p239 replies, interrupted transfers, privacy, deletion and playback as described in group 4.
- [ ] **5. Test background delivery and decisions.** Use both Wi-Fi and mobile data, locked screens, restart and revoked access. Open the exact private request after unlock. Verify one allowed effect, zero denied or stale effects, and one scheduled occurrence with the correct worker and workspace after reconnect.
- [ ] **6. Qualify the next preview.** Review privacy, pinned upstream compatibility and shutdown recovery. Repeat exact Android 8 and 17 inventories and separate fixtures, the physical signed upgrade, retention, a real Android installer update and public download checks. Publish accepted results and pause for review.

## Working agreement

- Build on the full app from `main`. Keep standalone Messenger as a reference. Preserve the original application ID, signing identity, connection, profiles, local history and offline startup choice.
- Implement each numbered group with its regression cases. Run focused checks, then commit and push a coherent change on the P0 development branch. Batch the full suites after integration. The phone is unnecessary for groups 1–6.
- Use two disposable Android emulators (API 26 and 37), the existing fake client, local HTTP fixtures and the isolated maintained Hermes candidate. Use synthetic conversations, media and receipts. Do not contact a personal chat, change live grants, switch Spark models or restart the Pi for emulation.
- Track **implemented**, **emulated**, **enabled on server** and **physically verified** separately. Tick a code item only when its stated check passes. Record the source revision, scope, counts and unresolved cases without private data.
- Keep credentials, tool arguments and message content out of logs. Preserve TLS, profile boundaries, explicit approvals and authenticated local inference. Never repeat an uncertain send, decision or job to discover what happened.

## 1. Same chat even when workers are offline

**Original first change.** Extend `MainMessengerFlowTest` with a writable synthetic existing conversation. Its beta.19 history fixture rejects writes. Reuse the standalone `MessengerUiTest` and `MessengerProcessTest` patterns in the full-app test source set.

- [x] **1A — Send and recover.** Persist the original submission ID before sending. Have the fixture accept the turn and drop the acknowledgement. Reopen from another process, check the original receipt and recover the reply without resending. Repeat for a lost stream, duplicate tap and missing receipt. Unknown stays visible until the original result is resolved.
- [x] **1B — Separate messages from project actions.** In the maintained dispatcher, keep greetings and independent conversation available during an active goal or a missing worker receipt. Hold actions requiring the unavailable owner, clarify ambiguous requests and retain the original assignment. Preserve Spark automatic routing and explicit model locks. If inference is unreachable, retain the draft and explain why.
- [x] **1C — Handoff.** In `MessengerLive`, `MessengerDrafts` and `CanonicalViewerController`, retain the same chat, profile and workspace. Show read-only history and preserve the draft while another writer holds the session. Reattach only after a confirmed handoff. Never steal a live session or silently start a replacement.

**Exit test.** For each of two project owners simulate both workers online, desktop only, portable only and neither. Keep the phone and inference connected. Each of the eight cases must produce one stored user message, one answer, one terminal receipt and zero worker calls for ordinary chat. Repeat with an active goal and unresolved work. Restoring a worker starts nothing automatically. Exercise phone network loss separately.

## 2. One Messages destination

- [x] **2A — Navigation.** Make Messages the default for connected messaging users. Keep classic Chat and offline AI accessible. Preserve drafts, search, quote, regenerate, pins, archive, timestamps and read-only reasons in API and shared chats.
- [x] **2B — Android entry points.** Route notification taps and reviewed external shares through `MainActivity`. Port the standalone document, text, photo, audio, video and multi-item share cases into the production manifest and main-app tests. Show destination, unsupported items and file limits before Send.
- [x] **2C — Isolation.** Change the selected profile with a draft, file or pending notification. Require a fresh match before opening. Verify cancel, app restart and repeated intents leave other conversations and the local-only flow unchanged.

**Exit test.** Cold launch, Back, sharing from another app and an alert all return to the intended destination. No intent automatically sends a message. Test both languages and pinyin on a compact screen.

## 3. Private inbox and request progress

- [x] **3A — Incoming first.** Connect trusted producers for independent notes, scheduled messages, job results, questions and alerts to the isolated gateway. Bind owner, source event and conversation. An idle phone can receive a message without sending first.
- [x] **3B — Durable catch-up.** Use `CanonicalInbox` and the existing read receipts. Start both emulators on one synthetic account. Disconnect one, deliver three ordered messages, acknowledge one on the other and replay an overlapping page. Reopen after process loss. Both devices must agree on order, unread count and exact read state. Repeat with a second profile that sees nothing.
- [x] **3C — Activity.** Persist ordered run and event IDs and a separate heartbeat. Show local receipt, gateway waiting, acceptance, actual model and host, safe tool summaries, progress only when reported, approval waits, writing, voice generation and final outcome. Show elapsed time and the last confirmed timestamp. Keep text events usable by another client.

**Exit test.** Simulate a delay before the first claim, a long read and an accepted worker that stops reporting. Advance a test clock across the stale threshold. Switch emulators mid-run, resume events and verify recovery and one final reply without a new prompt. Keep the real long read on the live checklist.

## 4. Two-way files and Kat’s voice

- [x] **4A — Send.** Unify attachment review in new and existing chats using `MessengerFileProtocol` and `MessengerTransfer`. Cover links, camera, multiple photos, PDF, text, Markdown, supported project files, audio and video. Show configurable limits, compression options, upload status and model capabilities.
- [x] **4B — Receive.** Deliver captionless and mixed media, generated images, citations, reports and downloadable project outputs. Add missing preview, zoom, playback, download, private retention, explicit export and deletion controls. Verify IDs, authorization and digests on every resume. Never fetch a link automatically.
- [x] **4C — Voice.** Connect recorded messages and server p239 replies using a synthetic audio response first. Support text, voice or both, optional transcripts, pause, seek and speed. Clearly distinguish server voice, microphone audio and local Kokoro playback.

**Exit test.** In both chat types, interrupt upload and download, cancel one transfer, resume another, reject corrupt or cross-profile data and open a reply with no caption. Expect one attachment identity and one delivery. Test unsupported media without silent loss. Reserve real model comprehension and listening quality for live acceptance.

## 5. Background alerts, approvals and scheduled work

- [x] **5A — Alerts.** Reconcile missing messages after process death, reboot and network changes. Show monitor health, permission loss and recovery. Respect consent, per-chat mute and quiet hours. Keep locked content generic. Run the separate Swipe tests and the driven System UI retap scenario in [the emulator recipe](#emulator-recipe).
- [x] **5B — Decisions.** Show verified profile, conversation, project, worker, workspace, action and scope after unlock. Exercise Allow once, Deny, clarification, revocation, expiry and stale taps. Drop the decision response and recover its receipt. Distinguish the decision from the execution outcome.
- [x] **5C — Project proof.** Attach a fixture workspace to a chat. Schedule one harmless occurrence. Disconnect after acceptance and reconnect after completion. Verify exact owner and path, one job, one allowed effect, no denied effects and no replay after either worker returns.

**Exit test.** Opening an alert causes no decision. Only the intended current request can be acted upon. Stale, denied and wrong-profile requests have zero effects. A second client can recover the same outcome.

## 6. Privacy, compatibility and release preparation

- [x] **6A — Data.** Review Room database and cache protection, test upgrade migration, configurable retention, deletion and access after profile changes. Assess biometric locking. Document who can read content. Make no end-to-end encryption claim.
- [x] **6B — Regression.** Investigate [Android 8 shard 0](https://github.com/DionCroft/Signal_Grove/actions/runs/49231229197/job/151471354133), which exceeded 6,000 seconds. Capture per-case progress, isolate slow or hanging classes and verify the exact test union on both APIs. Reconcile [missing upstream Hermes source paths](https://github.com/DionCroft/Signal_Grove/actions/runs/49231229239) against the deployed protocol without dropping assertions. Preserve the passing pinned SDK, shutdown and Windows provider checks.
- [x] **6C — Candidate.** Run the JVM, policy, lint, debug and instrumentation builds, full device matrix and separate fixtures. Test the signed beta.19-to-candidate upgrade on both emulators. Check identity, data retention and updater selection against a fixture feed. Preserve the release key and use a higher version code.

**Scope of 6B.** The [14 missing paths](contracts/2026-12-15-upstream-paths.md) are accounted for on both pinned trees. The checker still reports changes for review. The exact local test union passed on both API levels. The longest recorded Android 8 case in the previously stalled partition was under 22 seconds. The old timeout has no established root cause. [Current validation](VALIDATION.md#p0-messaging-implementation) lists the older hosted failures separately. General compatibility and live shutdown behavior remain open.

**Exit test.** Record passes, skips, failures and outstanding physical checks against the candidate commit. Keep the quality of synthetic transport evidence distinct from model or hardware acceptance.

## Emulator recipe

1. Start disposable Android 8 and 17 virtual devices with synthetic data. Verify serial, AVD name, API level, package and build hashes before running tests. Address each target explicitly. Run the full-app debug variant. The Messenger-only test source set does not run automatically in the full app.
2. Reproduce the [focused baseline](VALIDATION.md#p0-emulator-baseline) with AndroidJUnitRunner on both APIs. Add the new cases from each group. Keep mock services reachable independently of worker state. For cross-device checks share one isolated fixture store with distinct client identities.
3. Run the two named `ScheduledInboxLockedScreenTest` methods separately from standard CI, on an awake test AVD with Swipe, no credential, notifications granted and `scheduledInboxLockscreenFixture=true`. Run `scheduledSystemUiTapKeepsExactUnreadAlertAvailableForRetap` separately with `scheduledInboxShadeDriver=true` as well. The driver must identify the sole generic app notice at each marker before tapping. Verify that only the exact read alert disappears.
   For a paired restart check, install the full-app debug pair on two disposable, unlocked emulators with no screen credential. Run the following from the repository root with the actual serials and AVD names. Omit the final switch for process loss alone. The restart option reboots both named emulators once. An ambiguous reboot result stops the check.

   ```text
   python -B scripts/paired_inbox.py --run-paired-inbox --api26 emulator-5580 GroveMain19Api26 --api37 emulator-5578 GroveMain19Api37 --reboot-between-pages
   ```

4. Compare completed test IDs, fixture-side admission and effect counts, ordered event IDs and receipts. Save private logs outside Git. A timeout or an incomplete case list remains open. Close only the AVDs created for this run.

## Live acceptance when available

| Environment | Proof still needed |
| --- | --- |
| Approved private Pi | Compare the current runtime and database with the isolated candidate. The earlier comparison covered 19 of 94 paths. Preserve routing, authentication and grants. Verify an encrypted backup, rollback and idle window, then obtain separate activation approval. Confirm authenticated routes, profile isolation and ordinary text before enabling additional flows. Reconcile new writes before rollback. |
| Real Hermes and Spark | [One existing conversation passed](VALIDATION.md#live-test-chat-and-private-sign-in). Verify actual serving identity, both worker owners, real attachment comprehension using distinctive test content, independent delivery, p239 audio, long-read progress and one approved scheduled receipt after reconnect. |
| Xiaomi | [Signed upgrade and sample retention checks passed](VALIDATION.md#beta20-on-xiaomi). Retest background sign-in, automatic recovery and the media flows. The first Wi-Fi interruption required manual VPN recovery. On both Wi-Fi and mobile data, lock the device, receive a generic notification, unlock to the right request, allow once and deny separate harmless actions. Check VPN recovery, battery restrictions, restart, microphone and Bluetooth. Restore original network preferences. |
| Next accepted preview | After acceptance on the final source, publish the original-key APK with release notes, checksums, certificate, SBOM and evidence. Verify a public download and the Android updater. Keep Discord available as a fallback until the owner accepts the replacement. |

New offline AI development and stable promotion remain separate. After live acceptance and preview publication, pause for product review.
