# Changelog

## 1.1.0-beta.21 · Maintenance preview

- Added support for the new Hermes scheduling schema route under the same management address. Updated the production package to version code 127. Verified signed upgrades from beta.20 on Android 8 and 17 emulators.
- Added lab-only browser activity, review and receipt handling to the shared source. Live browser control stays disabled in this release.
- [Update instructions and upstream limitations](docs/releases/1.1.0-beta.21.md).

## 1.1.0-beta.20 · Private messaging preview

- Added conversation delivery checks, Android sharing and server-dependent attachment and inbox support. [Known limits and device checks](docs/releases/1.1.0-beta.20.md).

## 1.1.0-beta.19 · Integrated Messenger

- Open Messenger from Home or Chat. Search, reconnect and check receipts in an existing Hermes conversation.
- Review a new text follow-up with Regenerate reply. Keep draft protection, private media review and per-chat notification controls in the full app.
- Verify a remote conversation identity before accepting history, stream or recovery updates.

## 1.1.0-beta.18 · Kokoro offline voices

- Install the optional Kokoro v1.1 pack from **Voice → Read aloud** on ARM64
  devices. Preview two English and two Mandarin voices, adjust speech speed,
  and read replies aloud offline from Hermes or Phone Chat.

## 1.1.0-beta.16 - Signal Grove branding

- The wide navigation rail displays the Signal Grove launcher logo.
- **Settings → About & security** credits Dr Dion Mariyanayagam.

## 1.1.0-beta.15 - Dark themes

- Choose Moonlit Grove, Midnight Observatory or Amber Terminal in
  **Settings → Make it yours → Dark themes**.
- The palette covers the main app and on-device AI. Android's system-bar
  icons adapt to the selected palette, which stays selected when the app
  reopens.

## 1.1.0-beta.14 - Shared Hermes chats

- Open **Continue in Hermes** from conversation history to send a
  follow-up in the same chat on a supported Hermes profile.
- Follow live activity and view the final reply when the gateway has
  settled the turn.
- Open a pending approval and choose **Allow once** or **Deny** for
  that request.
- Reopen the chat to check a known message receipt after reconnecting.

## 1.1.0-beta.13 - Living Grove

- Home's pixel observatory changes at dawn, daytime, dusk and night.
- The calendar brings seasonal foliage, snow cover and occasional visitors,
  meteors, fireflies or rainbows. Offline skies follow the local calendar.
- The Home weather control can use a chosen town's weather through Open-Meteo.
  The Home scene still updates with an offline sky when weather is unavailable.
- Gentle scene transitions and pixel motion follow Reduce motion and pause
  with the Home screen in the background.

## 1.1.0-beta.12 - 26 November 2026 - Compact offline chat and Hermes Activity

- Open offline setup from the phone composer menu. Compact title and tab
  layouts leave more room for chat, models and history. The return-to-Hermes
  and draft status controls stay with the composer when the keyboard is open.
- See which tool Hermes reports as open in Chat while a run is active.
- See the exact MCP server and the resolved skill name in Activity when
  the connected Hermes runtime reports that information.
- Compare Hermes event times with phone receipt times. Activity
  preserves reported subagent interruptions and timeouts.
- Reviewed Windows workers verify the approved checkout at queue
  reservation, claim and launch. Reconnecting can recover the original
  approved receipt through the scoped worker route.

## 1.1.0-beta.11 - 24 November 2026 - Activity, context and scheduling preview

- Open Hermes Activity in Chat to see scoped tool and subagent events,
  reported outcomes, timing and the runtime recorded for the run.
  Read-only history explains missing saved text and unavailable activity.
- Preview upcoming schedule occurrences with time-zone offsets and the
  missed-run policy. Review edits to paused schedules and decisions
  for individual project occurrences when supported by the server.
- Keep the phone helper's consent and draft handoff controls within
  reach when the Android keyboard is open on compact displays.
- See the exact formatted phone prompt budget and what fits before sending.
  Review earlier turns while keeping the draft. The tested larger LFM3
  windows remain experimental.
- Read context and compression reported by the followed Hermes session
  separately from the phone model’s context.
- Review the enrolled worker before browsing a registered workspace from a
  followed chat. Supported servers return bounded read-only file previews.
- Select phone-history dates directly in the search form. The optional
  offline helper uses only the redacted phone observations explicitly
  approved for that request.
- Verify delegation recovery after SQLite contention and keep a gateway
  drain pending while the original ledger still records unbound work.

[Release coverage and remaining checks](docs/VALIDATION.md#beta11-public-release).

## 1.1.0-beta.10 - 21 November 2026 - offline AI and reliability preview

- Edit, regenerate and branch local chats. Search, pin, archive and export
  phone history, and review encrypted backups before restoring.
- Continue from selected turns or a reviewed summary. See prompt context
  and per-model performance settings in the phone chat and model library.
- Manage reviewed LFM3 and Qwen downloads and compatible GGUF imports.
  Review model updates and retain existing chat bindings.
- Ask questions about supported local documents, use local writing presets,
  review personal profiles, and open a foreground-only temporary chat.
- Keep chat actions reachable when the keyboard leaves little room. Apply
  edited offline Voice transcripts from a fixed action above the keyboard.
  Keep the Hermes return and draft status beside the compact composer.
  Short chat screens put setup links in the scroll area.
- Use the updated llama.cpp b12556 engine and a model-free setup checklist
  with searchable troubleshooting.

[Release scope and checks](docs/releases/1.1.0-beta.10.md).

## 1.1.0-beta.9 - 13 November 2026 - experimental preview

- Publish the original-key code114 APKs at the owner's request, from exact
  reviewed main-history source0ee08e3, with checksums/certificate/SBOM/provenance.
  All six anonymous public downloads and GitHub digests verify.
- Include optional offline text chat/history, native Stop/recovery, LFM3 download
  and compatible GGUF import/management, static setup guidance and a grounded
  offline helper. Model weights remain separate licensed downloads.
- Retain source-backed 1,011 JVM, zero-error lint and complete1,135 API26/
  1,136 API37 standard evidence; seven selected debug-phone native methods have
  positive evidence across identified companions. Full compatibility and final
  exact-production-phone acceptance remain open; all old failures are preserved.
- Keep the full audit paused and stable1.0.0 unchanged. This preview availability
  does not close unfinished worker/project/automation/integration/device gates.

[Published assets, exact checks and known limits](docs/contracts/2026-11-13-beta9-public-preview.md).

## Earlier beta.9 development checkpoints and continuing audit

- Verify 20 real native-owner room-read checks and the complete standard Android
  source2970 gate (1,135 API26 / 1,136 API37). Keep real shutdown/worker findings
  and exact-head CI separate.
- Extend the isolated real-source auth probe to current stable Hermes:87 cases
  cover auth, deployment headers/cookies, async admission, real loader helpers
  and start-entry/PM suppression with explicit stopping adapters,
  preserving old revisions and strict source/environment guards. No compatibility
  baseline waiver or full live-server claim is added.
- Build fresh clean b182ae8 original-key beta.9 APKs, verify 1,006 JVM cases and
  both lint/native/signing variants, and prepare matching 183-component runtime
  inventory/checksums/provenance. Stage the checked production APK for the normal
  phone installer; upgrade/live retention, compatibility/CI and publication
  gates remain. [Exact candidate](docs/contracts/2026-11-12-reviewed-main-beta9-candidate.md).

- Accept an already-clear reviewed default keyboard during owned API26 CI setup,
  while preserving strict native geometry, exact actions and original app checks.
  Both fresh-tip/clear native paths and four focused app cases pass; complete
  final hosted coverage remains separate.
- Verify original physical cold/restart recovery through one approved normal
  Android restart: retain models/history/settings, never auto-load/replay, and
  keep intentional interruption separate from the two positive cases.

- Verify current-source native process interruption and cold recovery: retain the
  interrupted turn, perform zero automatic loads/replays, and generate only after
  a fresh explicit send. Guest-reboot acceptance remains open; failed/unknown
  outcomes are retained without replay or data reset.

- Verify the full recommended-model HTTPS resume/hash/atomic installation on a
  foreground physical phone in 27,010 ms, with unchanged timing guards and scoped
  deletion. Retain prior freezer/timeout failures and owner data; restore the
  temporary USB-awake setting. Lifecycle/release gates remain separate.

- Fix stalled model-download cancellation when the I/O dispatcher is occupied.
  Add two reproduced regressions; all 1,006 JVM tests pass. Native cancellation and
  explicit discard pass on phone/emulator; resume failures and phone-freezer
  recovery remain documented. No timeout or transfer verification is relaxed.

- Prepare beta.9/code112 with original package/signing identities. Store DEX
  uncompressed/aligned after reproducing an ART inflation startup ANR; retain
  emulator UID/core data and verify local-AI UI on API26. Larger APK size and
  incomplete download/physical/release gates are recorded; no release is claimed.

- Verify Windows pipe ACL ownership with binary SID and exact rights checks,
  including Administrator SID aliases and refusal of group-wide grants.

- Add an opt-in Windows owner-only pipe for worker file reads, with actual peer
  verification, bounded message I/O, cancellation and submission uncertainty.
  Fix grant creation racing provider retirement. Live broker/actor policy,
  Hermes and Android integration remain separate.

- Add bounded worker-broker read frames with fresh context/revocation checks,
  explicit provider retirement, correlation and duplicate-request refusal. Fix
  close-during-context-validation content disclosure before deployment.
  Authenticated transport and Android integration remain separate.

- Add an internal registered Windows workspace read provider with actor/profile
  fencing, full 128-bit root/entry identities, bounded listings/previews and native
  junction/hard-link/rename protection. Add a strict Windows CI gate; broker,
  Hermes transport and Android file-browser integration remain separate.

- Execute the complete standard device set in two owned shards per API, with
  installed-APK identity, explicit inventory-only evidence and a required native
  union check. Reject missing, duplicate, failed or altered case evidence; keep
  model prerequisites, prior failures and lifecycle/release acceptance separate.

- Prepare the reviewed default keyboard on fresh owned API26 CI emulators with one
  explicit first-use-tip dismissal and verified hide/reopen geometry. Retain exact
  receipts and failed attempts; preserve all app visibility, consent and native
  tap assertions, suite coverage and separately declared model gates.

- Verify project conversation grouping and stored review against both actual
  Hermes owner revisions on both Android APIs, with exact profile/root isolation,
  excluded-session filters, preserved discovery cache and zero work effects.
  Retain shutdown findings and the independent hosted keyboard-occlusion failure.

- Add explicit project conversation navigation with visible window limits, verified
  profile/home transport and the existing separate canonical resume consent.
  Reject foreign metadata and stale selections; keep read errors visible in the
  project dialog. Preserve all original source-watch vectors and release gates.

- Bound native dialog test dispatch to one forwarded DOWN, recording redacted
  event/window diagnostics and the actual Cancel effect. Keep warnings and
  failed inputs rejected. Verify shared controls after preserved emulator
  recovery and retain failed attempts and separately scoped hosted results.

- Verify native Android profile attachment, genuine sibling retirement and exact
  receipt/cursor Room persistence against both reviewed Hermes versions on both
  Android APIs. Keep default live state isolated, refuse unavailable named
  profiles without another durable claim, and retain upstream shutdown findings.
  Add a normal-CI mock contract plus closed real-fixture RPC/CLI boundary policies.

- Separate standard Android CI from 11 explicit model/input-dependent methods,
  publishing their not-run prerequisites while preserving strict skip rejection.
  Validate the exact filter on both APIs and allow a bounded complete-suite budget
  based on the observed API37 timeout; keep per-test checks and no-retry execution.

- Connect live views to the selected Hermes profile through its supported
  profile-bound Webapp ticket when the launch home differs. Recheck actor/home,
  retain legacy launch-profile support and show translated unavailable-address
  advice. Keep malformed responses, disconnects and unknown work out of replay.
  Add shared JVM/Android wire cases and guarded source review without erasing
  historical findings; retain the separate native Cancel and end-to-end gates.

- Let active main Android CI finish during regular chunk pushes; queue the latest
  pending head while retaining superseded-run cancellation for pull requests.
  Preserve the complete device suite, checks and deadlines.

- Add supervised real-Hermes profile-ticket/retirement probes for both reviewed
  revisions. Verify native authentication, Webapp-only named-profile binding,
  one-use tickets, stale workspace refusal and unchanged independent stores.
  Retain the real shutdown finding and the separate Android implementation gap.

- Keep saved replies readable with larger text by placing the on-device AI
  action in Chat's existing control row. Retain its full translated accessibility
  label and explicit 48 dp size. Verify native replies, details, draft cancellation
  and history-keyboard controls at the CI font scales.

- Keep Hermes-marked hidden messages out of saved chat history, preserving raw
  paging offsets. Retain cached messages on malformed/inconsistent pages or a
  changed reported continuation; show translated advice without parser snippets.
  Verify closed Desktop history and profile isolation against two real Hermes
  pins on Android API 26/API 37, with independent host/phone database checks.

- Explain reported busy, compression and permission workspace refusals with
  translated advice, keeping raw diagnostics private and uncertainty guarded.
  Verify real transcript-lock refusals and unchanged directories on both Hermes
  execution pins and Android APIs without inference, retries or local review.

- Explain uncertain workspace changes in English, Chinese and pinyin, including
  their exact request ID and the need for independent host receipt inspection.
  Verify real committed-result loss on both Android APIs and Hermes pins: Room
  retains unknown state and blocks another write without retrying or clearing it.

- Keep canonical channels open for registered empty-scope host notifications while
  preserving private-event, profile and approval guards. Verify Android native
  sign-in, tickets, reviewed workspace mutation, persisted Room receipt and fresh
  readback against two actual Hermes runtimes; retain shutdown/history limits.

- Add explicitly reviewed Hermes-host workspace changes with exact revision and
  generation fences, durable one-send ACK/unknown receipts and selectable request
  IDs. Keep independent directory readback and Windows worker binding separate.
  Verify large translated actions above the native keyboard and native Cancel.
- Add a bounded actual-Hermes workspace mutation probe with process-exit/store
  evidence and additive source watches; preserve every historical contract digest.

- Add an isolated actual-Hermes owner-runtime conformance probe for native
  identity, one-use tickets, profile isolation and owner loss. Surface its real
  shutdown finding explicitly; preserve the narrower transport acceptance.

- Keep the complete translated receipt-return caption inside its small pixel
  button at larger text sizes, preserving the existing action and layout.

- Keep host-Kanban Cancel visible in the dialog footer while receipts and body
  content change. Preserve unknown outcomes and approval checks, with a translated
  scroll regression and the existing cancellation workflows retained.

- Explain unavailable saved history while preserving cached messages. Scope read
  feedback/loading to the exact selection and connection so late responses cannot
  restore a previous error. Keep long errors compact with full scrollable details
  and reachable controls at larger text sizes. Add native and transport regressions.

- Make the preserved canonical-fixture guard portable across Python versions by
  checking its exact original source, uniqueness and lack of decorators. Retain
  all negative boundaries; print the actual Python version in CI diagnostics.

- Keep large multiline room-button labels clear of rounded corners by applying
  the pixel theme's small cut-corner shape. Preserve existing navigation and
  condense the current audit state while retaining its validation history.

- Verify actual standalone room reads against three immutable Hermes revisions on
  three native emulator profiles, retaining exact transcript/room/execution-ledger
  invariants. Explain that standalone rooms can be shared across profiles.

- Add a translated, read-only Hermes room browser with exact profile/home checks,
  ticketed list/detail reads, opaque pagination, explicit stale/unknown status and
  lifecycle cancellation. No room write or automatic work retry is introduced.
- Extend source drift checks to205 modules with complete original/reviewed room
  dependency guards while retaining every earlier source and policy assertion.

- Add an internal typed room capability/page/state foundation with opaque server
  pagination, immutable scope bindings, Unicode/UTF8 bounds and private-field
  exclusion. Authenticated room reads, browser and approved controls remain next.

- Hide private canonical reasoning/thinking payloads while preserving applied
  event cursors. Use reviewed public reply/tool/subagent preview fields and guard
  the real stream/replay/transport/payload sources. Validate overlapping actual
  replay/live events and Room cursor progression on three emulator profiles.
  Full exact-head hosted acceptance remains open; d0 beta.8 assets are unchanged.

- Verify canonical viewer initial cursors and authenticated outer heartbeats
  against pinned stable/prior/main on three emulator profiles, with Git-bound
  source imports, native layouts and finite fixture refusal tests. Advancing
  real-source activity and full exact-head hosted acceptance remain open.

- Add a foreground canonical activity viewer with explicit restore/adoption consent,
  applied-cursor recovery, heartbeat ownership checks and lifecycle/update guards.
  Local JVM/Compose/Room gates pass; actual-source and full hosted acceptance
  remain required. This viewer is excluded from the d0 beta.8 release candidate.

- Add internal reviewed canonical session eligibility/adoption, durable unknown/
  acknowledged receipts and bounded attach-first replay. Validate real stable/
  prior behavior and recovery on preserved emulators; canonical UI and worker/
  workspace rollout remain in development.

- Add a separate authenticated canonical handshake with strict actor/profile/home
  and runtime binding, typed sibling-identity refusal and bounded wire parsing.
  Add actual stable/prior Android conformance and source drift guards. Explicit
  conversation attachment/adoption and its UI remain in development.

- Build Windows intermediates and project/Kotlin caches on E:, preserving source
  and hash-verified final APK/report paths in the checkout and existing keys.

- Add the bounded canonical event replay reducer, with exact owner/cursor fences,
  atomic replay/live reconciliation and actual stable/prior dispatcher vectors.

- Add authenticated project inventory/detail conformance through the Android
  repository and pinned real Hermes WebSocket dispatch, including profile/actor
  isolation and ticket refusal checks. File/workspace adoption remains separate.

- Extend authentication drift guards through the private-grant producer and
  saved-gateway callback dependencies, with isolated main-source regressions.

- Added native client TCP/loopback conformance coverage with separate local and
  pinned real-Hermes fixture modes; validation and deployment scope stay explicit.

- Added a pinned real-dashboard native-auth/profile-history regression matrix;
  Android/browser, deployment and real identity providers remain separate checks.

- Added a bounded recent-runs read in the authenticated host schedule detail.
  Private run text requires reveal; refresh, close and connection changes clear it.
- Refuse missing or mismatched run ownership. Reviewed Hermes versions omit the
  profile on script output, so that history currently requires the dashboard.
- Labels distinguish recorded models and reported activity from live execution.


## Unreleased

- Add an independently pinned prior Hermes source and attachment-first replay matrix. Retain the stable46 checks and older replay-first counterexample; recover disconnected/racing events once without replaying unknown work. Test infrastructure only; app transport remains unchanged.

- Extend the real Hermes authority probe through its canonical dispatcher: strict wire schemas, session resume, permission refusals and reconnect event catch-up without duplicate events or unknown-work replay. No application protocol or deployed changes.

- Add a repeatable Windows component probe against pinned real Hermes authority modules for owner/profile gates, subscription cleanup and durable unknown-work recovery. Existing dependencies and fresh isolated SQLite fixtures only; deployed transport and workspace/worker acceptance remain separate.

- Synchronize Demo navigation tests against the actual keyboard and stable Send control, retaining the original single tap/completion assertions and bounded native failure diagnostics.

- Keep the conversation-history footer above the keyboard on compact Android31+ screens by measuring the hosting activity viewport; retain scrollable multilingual filters and the older Android inset path.

- Keep multilingual status-form and review actions readable above the keyboard and system bars, with short accessible read captions, scrollable headings and unchanged explicit approval guards.
- Keep Windows Kotlin daemon files in the configured temporary work root, including paths with spaces.

- Make review generation observable in unpublished task status/override and project dialogs, retaining existing scope, approval and durable no-replay guards. Add two generation-only native regressions and verify the forms/related flows on both owned emulator versions.

- Add private reviewed host-task status forms, complete connected-impact review, exact task-ID/latest-impact approval, scoped receipts and separate requested/reported/observed outcomes. Pending work drops old approvals across profiles; uncertain requests never replay. Development only; actual-server and full new-head gates remain required.

- Add private native task model/provider and reasoning set/clear forms with scoped fresh reviews, next-dispatch effects and explicit unavailable states. Development branch only; status/worker controls and full hosted acceptance remain separate.

- Refresh Kanban/project review identity even when visible management state is unchanged, keeping stale confirmations closed and fresh read reviews available without changing request/receipt safeguards.

- Keep multilingual history filters and rows in one scrollable body. Use a compact read-only chat bar with a scrollable full explanation so large text leaves room for messages and controls. Keyboard-aware layout, intentional initial focus and a real Android-input paging/Close regression now pass on API26 and API37; full release gates remain open.

- Include existing Desktop, Discord and other Hermes session origins in paginated conversation history. Add loaded-row source filtering and a reachable multilingual Load more footer.
- Keep non-API and unknown histories read-only across the UI, request builder and operation repository; retain origin metadata without a Room migration. Preserve legacy API caches and existing pending work.
- Add 12 JVM and 14 device regressions for origin parsing, partition isolation, storage, paging, actual history reads and blocked foreign writes. Three related chat regressions also pass locally. The original-key production candidate was installed on the owner phone without a data reset; existing Desktop/Discord histories, a post-upgrade reply in the same API chat, retained sign-in and project metadata reads were verified. Hosted device and release gates remain separate.

## 1.1.0-beta.8 — 2026-11-08

- Follow freshly observed serving-model status for new turns with Automatic;
  retain explicit choices, session locks and frozen requests. Offer reasoning
  and service presets supported by the server.
- Recover interrupted identity/profile reads without replaying mutations.
  Include existing-history browsing and stored-project metadata access.
- Verify original-key phone upgrade, a fresh Automatic reply and an existing
  read-only Desktop transcript. Project details after upgrade are owner-confirmed.
- Publish five hash-verified assets, runtime SBOM and original APK certificates.
  Stable1.0.0 remains latest. Cached unavailable entries and persistent prior
  error banners remain documented audit follow-up. See [release scope](docs/releases/1.1.0-beta.8.md).

## 1.1.0-beta.6 — 2026-11-06

- Avoid native session title collisions when several conversations start with the same text. Generate a sanitized, Unicode-safe label with a stable session-derived suffix while preserving the complete user message and existing conversations.
- Add actual send-path regressions for repeated opening text, multiline Unicode and explicit per-turn model selection while the saved server default differs. Do not automatically switch/load models or clear session locks.
- Preserve original packages, signing identities and data; see [hotfix scope](docs/releases/1.1.0-beta.6.md). Broader audit and task-override form work continue separately.

## 1.1.0-beta.5 — 2026-11-06

- Distinguish the verified serving model, saved Hermes default, next-request selection and last chat-reported model. Add Home/Chat access, foreground refresh and explicit cached/error states through the optional authenticated runtime observer.
- Separate Dictation and Read aloud, explain unavailable offline engines and offer Android speech/voice setup. Keep on-device recognition and offline read-aloud defaults.
- Add an offline multilingual Hermes setup guide and reviewed host project/Kanban administration, task creation and dependency controls with durable uncertainty handling.
- Expand upstream authentication, plugin recall/isolation and profile-status guards without replacing the original compatibility baseline. Preserve packages, signing identities and existing app data.
- This is a preview; live/provider/hardware coverage and the remaining automation/configuration audit work are tracked separately. See docs/releases/1.1.0-beta.5.md.

## 1.1.0-beta.3 — Signal Grove

- Rebrand the Android client as Signal Grove across the launcher, app header, notifications, widgets, sign-in callback, updates and documentation. The longer header wraps on narrow/large-text screens.
- Preserve Android package/data identities, signing keys, task-backup format and the existing GitHub update feed so installed versions can upgrade normally. See docs/BRANDING.md.

## 1.1.0-beta.2 — 2026-11-04

Second preview: physical-pixel motion/progress refinements and the reviewed management follow-up below. The broader Hermes parity audit remains active.

- Keep uncertain listener-scoped endpoint probes blocked across profiles at the same dashboard, including claims arriving during preflight. Reuse private exact-request local review, with clearer shared-work wording and a shorter fresh approval label. Ordinary profile-scoped MCP probes remain separate.

- Keep uncertain Team Gateway requests blocked across profiles at the same dashboard address. Hide another profile’s original receipt details and require a fresh explicit grant for local uncertainty review, including when the original profile or connection was removed. Sending requests remain protected.

- Sharper physical-pixel scenery and a draw-only eight-frame ambient clock, paused in the background or with reduced motion. Accessible stepped progress bars now match the pixel interface, including verified update downloads.

- Approved Team Gateway link-code creation and original-code recovery: encrypted local copies, explicit status checks, honest unchecked/used-or-expired states, private reveal, sensitive clipboard copying and separately reviewed bot handoff with fresh scope/status checks. Unknown requests never auto-mint replacements.

- Reviewed connector-managed Team Gateway account unlinking: fresh private target approval, one durable send, acknowledgement separated from account-list observations, encrypted original-target recovery and separately approved local cache clearing. Interrupted requests retain uncertainty and are never automatically repeated.

- Private Team Gateway account review, verified against the instance launch profile, with hidden account details, read-only unknown authority, and a separately approved Portal handoff that rechecks its destination before opening. Code creation, status and connector-managed account removal each have separate reviewed controls.

- Reviewed, profile-scoped channel setup: dynamic platform catalogs, private allowlist/routing inspection, separate enable/keep/replace/clear drafts, exact save approval, and host-reported connection/access posture. Durable uncertainty and ACK/readback separation preserve privacy across connection changes. Team Gateway linking and onboarding remain separate work.

- Stage discovered endpoint addresses, API modes, model catalogs and selected model aliases into a local draft. Saving requires a separate review; changing a returned address clears a newly entered key. Alias saves disclose canonical routing and any shared reasoning overwrite, preserve private details and distinguish accepted saves from configuration observations.

- Fix management pending-operation guards across inference connections pointing to the same dashboard/profile. Schema 10 retains and re-keys historical receipts, keeps other connections’ details private, and allows explicit local review after an original credential is removed. Sending requests cannot be cleared; no request is replayed. OAuth ownership and chat/inference scopes remain separate.

## 1.1.0-beta.1 — pixel interface and approved updates

- Original orbital-garden pixel scenery, Starhaven Grove palette, stepped panels and navigation icons, tactile buttons and gentle screen transitions. Readable native typography, saved-theme preservation, large-text support and app/system reduced motion.
- Public GitHub release checks on opening/resuming the app, stable/preview selection and explicit release review before download. Private downloads verify SHA-256, size, package, increasing version and the installed signing certificate before Android’s approved installer opens. Active Hermes work delays installation; cancel and restart never silently install.
- The audit follow-up below remains in progress. This preview is not a claim of complete Hermes feature parity.

### Audit follow-up included so far

- Reviewed gateway schedule pause/resume/removal, known selector-collision refusal, durable single-send receipts, exact acknowledgements and separate configuration/run outcomes.

- Explicitly reviewed gateway schedule reads through single-use ticket authentication, exact profile proof and non-reconnecting bounded JSON-RPC.

- Reviewed installed-skill availability and curator lock controls, plain-text SKILL.md inspection, essential-skill protection and scoped durable receipts.

- Reviewed advanced schedule creation with an explicit paused-schema gate, typed runtime/automation fields, preserved empty toolset allowlists and cron-specific durable receipt observation.

- Explicit management-profile advanced schedule inventory and exact-ID details, with bounded metadata, unknown-state handling and separate inference/management caches.

- Strict dependency SHA-256 verification, metadata/bypass policy checks and a checked multi-platform aapt2 baseline.

- Reviewed MCP OAuth start, exact persisted flow identity, transient browser destinations, explicit retry-aware status refresh and separately acknowledged cancellation.

- Reviewed MCP catalog installation with masked declared inputs, stale-manifest refusal, accepted/background distinctions and explicit host-setup limits.

- Typed MCP HTTP/stdio server creation with reviewed provisioning, protected existing names and receipts that omit secrets.

- Reviewed, profile-scoped MCP connection tests and enable/remove controls, with independent durable receipts and explicit uncertainty review (schema 9).

- Independent dashboard sign-in using browser PKCE, encrypted management sessions, explicit authenticated profile selection and scoped MCP inventory.

- Encrypted named API connections, guarded switching, explicit token-rotation boundaries and read-only cached history after credential removal.

Connection/submission isolation for delayed controls and run replies; preserved compatibility assistant history with distinct response outcomes; monotonic approval state and atomic decision claims; verified 5000-character cron prompt limit, known refusal handling and safe structured HTTP error metadata. 46 JVM tests and 38 connected tests each on API 26/36 passed. See docs/AUDIT_FOLLOW_UP.md.

Read-only server details now includes advertised capabilities, payload-based readiness, provider/model inventory, installed skills and API-server toolsets. Connection-scoped loading, offline startup preservation, explicit provider probing, lazy model lists and bilingual/pinyin scrolling are covered by 48 JVM / 43 API 36 cases and targeted large-text API 26 checks.

Hash-checked durable full requests, stable advertised conversation keys for new chats, atomic submission receipts and schema 5 migration are implemented. Per-conversation request cleanup accompanies cache deletion. 55 JVM and 45 connected cases each on API 26/36 passed.

Per-connection requested model/provider/reasoning/service-tier choices now feed frozen requests across Runs, session and compatibility transports. Catalog restrictions, explicit manual IDs, preference isolation, compact chat controls, keyboard adaptation and reader-respecting streaming are verified by 59 JVM / 49 connected cases each on API 36 and large-text API 26.

Reviewed session model locks, forks, steering and safe metadata are implemented with schema 6 durable mutation receipts. Legacy compatibility conversations retain local history and transport through capability upgrades. Targeted settings patches prevent stale appearance saves from restoring older connection or speech/privacy flags.

Android 17 local-network permission and explicit Settings controls now support private-address Hermes connections, with DNS/literal-address guards and revocation checks. API 37 emulator coverage adds a real deny/grant/connection flow. Test-only Espresso is updated to stable 3.7 for current platform input support.

Parallel tool-call pairing, public subagent lifecycle/lineage, server-reported runtime and usage, explicit incomplete outcomes, and SSE run-identity checks are implemented. Schema 7 preserves legacy activity and keeps accounting available independently of refreshed transcript IDs. Recent views are bounded, with no inferred zero usage or provider invoice.

Structured image history now preserves typed image parts in scoped private files, with bounded metadata-only Room references and schema 8 preservation. Inline images are oriented, resized and stripped of source metadata; previews can be enlarged, and remote links open explicitly in the browser. Exact Runs/session/compatibility image envelopes and smaller-page history GET recovery are implemented. Picker/share-target input follows as a separate chunk.

Native image picking now stages up to three private, cancellable, connection/conversation-bound previews. Sending remains separate, including image-only messages. Lost-admission recovery retains the original pixels/body/key/channel after a different draft image/model is chosen; explicit retry restores original JPEG bytes into a reviewable draft. Temporary drafts clear on context change/process restart, and Demo forks copy their image cache. Reviewed image sharing into the current draft is implemented, with caption append, bounded content-URI parsing, selected-target review, cancellation and pending/consumed state across recreation.

## 1.0.0 — 2026-11-02

Stable signed community release. Task JSON backup/reviewed migration, strict consent choices and visibility, bounded import parsing, credential/header hardening, current screenshots and user/compatibility/security/signing documentation. 43 unit tests, 30 device cases each on Android 8 and 16, plus large-text/tablet reruns passed. Production install and real file-picker task round-trip verified. See docs/releases/1.0.0.md.

## 0.4.0

Opt-in private best-effort notifications, local-task widget, confirmed job create/edit/pause/resume/run/delete, durable uncertain mutation receipts, atomic encrypted connection snapshots and schema 4 preservation. 39 unit / 26 connected cases passed. See docs/releases/0.4.0.md.

## 0.3.0

On-device speech policy, optional foreground read-aloud, persisted tool events, durable explicit approvals/clarification, exact prompt verification, ambiguous-delivery handling, cursor-based run recovery and replay-gap fallback. Schema 3 preservation and 33 unit / 20 device cases passed. See docs/releases/0.3.0.md.

## 0.2.0

Session search/pagination, local pin/hide, guarded rename/delete, atomic history synchronization, task notes and calendar-aware filters, offline read-only job snapshots, and schema 1→2 preservation tests. See docs/releases/0.2.0.md for validation.

## 0.1.0-alpha — 2026-11-01

Initial native Kotlin/Compose implementation: four themes, English/Chinese/pinyin, authenticated HTTPS capability discovery, persistent API-owned conversations, Runs/session/compatibility streaming, explicit approvals and status recovery, Room tasks, read-only jobs, Demo mode, speech transcription, documentation and CI. See validation for build/runtime evidence and README for alpha limits.
