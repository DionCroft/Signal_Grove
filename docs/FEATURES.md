# Current feature and validation matrix

## Beta.21 preview

The [maintenance preview](releases/1.1.0-beta.21.md) preserves Messenger and local AI. The experimental browser controller requires the [isolated debug lab](BROWSER_BUILD_PLAN.md). No phone model is allowed to operate a browser in this release.

## Published beta.16 preview

The wide rail displays the launcher logo. Settings → About & security
credits Dr Dion Mariyanayagam. [Release and verification](releases/1.1.0-beta.16.md).

## Published beta.15 preview

Moonlit Grove, Midnight Observatory and Amber Terminal add three built-in dark
palettes. Change them in **Settings → Make it yours → Dark themes**. The
selection applies to the main interface and on-device AI, persists across
restarts and works offline. The five light palettes remain available.
[Theme gallery](screenshots.md#beta15-dark-themes) · [Release and verification](releases/1.1.0-beta.15.md).

## Published beta.14 preview

Open a supported existing conversation from Chat history. The authenticated
gateway attaches to the original session for follow-up prompts, live
activity and one-time approval decisions. Signal Grove can check an
acknowledged admission after reconnect. Native eligibility and permission
come from the selected Hermes profile.
[Using shared chats](USER_GUIDE.md#continue-a-shared-hermes-chat-beta14) · [Release and verification](releases/1.1.0-beta.14.md).

## Published beta.12 preview

The phone composer opens offline setup and keeps return-to-Hermes and
draft controls reachable with the keyboard visible. Hermes Activity
can show the currently open tool, MCP server, resolved skill, event and
receipt times, and subagent interruptions when the connected runtime
reports those fields.

A reviewed Windows checkout is checked at reservation, claim and launch.
The scoped receipt route supports reconnect recovery where the runtime
and worker advertise the necessary capabilities. Physical Pi-to-Windows
execution and scheduled receipt recovery remain in the live audit.
[Beta.12 release and verification](releases/1.1.0-beta.12.md).

## Published beta.11 preview

The scoped Chat Activity view uses retained Hermes reports. Model and
provider labels depend on a matching run report. Blank read-only replies
explain missing saved text, and the Activity view explains unavailable
details. The phone prompt review shows which context fits and keeps the
draft when a request exceeds its budget. Workspace browsing and schedule
controls depend on the matching server capabilities and permissions.

The integrated fixture checks covered Activity, history, migration, reconnect,
workspace attachment and scheduling on Android 8 and 17. The final exact
matrix and original-key physical Xiaomi upgrade passed. Live workspace and
scheduler execution remain separate audit items.
[Beta.11 release record](releases/1.1.0-beta.11.md).

## Published beta.10 offline AI and compact UI

The preview adds local chat branches, history search and protected
backups, earlier-turn selection, reviewed summaries, model-specific
performance controls, local document questions, writing tools and
personal profiles. It also improves the compact Voice and Temporary
chat keyboard layout. The exact signed APK supports Android 8 and
newer. Offline inference needs a compatible 64-bit phone and a model
file you choose.

The release passed 1,203 JVM and 1,179 hosted policy cases, with
1,241 Android 8 and 1,242 Android 17 standard device methods.
The physical upgrade verified saved Hermes history and stored projects
along with a generated offline LFM3 answer.
[Release](https://github.com/DionCroft/Signal_Grove/releases/tag/v1.1.0-beta.10) · [Exact scope](VALIDATION.md#published-beta10-release-verification).

## Resumed UI checkpoint - 18 November 2026

The full goal is active at the owner's request. UI navigation now observes the
actual enabled Home action and requires Chat after one click. Phone-draft Cancel
uses fresh complete-control/native-caption geometry within the original bounded
readiness budget. Four new regressions include an actual late keyboard; no input
retry or submission/retention assertion is removed.

The same final APK pair passes 27/27 selected UI/history methods on each API26/
API37, plus 1,011 JVM cases/97 reports and zero-error lint (51 debug/50 release
warnings). Earlier failures, emulator framework/overlay faults and historical
cause uncertainty remain preserved; full standard/physical/release gates are
separate. OF-01 is next, followed by the remaining offline backlog. No new offline
feature or APK release is claimed by this UI checkpoint.

[Source-bound checks and retained failures](contracts/2026-11-18-ui-readiness-and-phone-draft-viewport.md).

## Owner-requested pause - 15 November 2026

The full goal is **paused**. All four acceptance priorities and every original
audit/local-AI/release requirement remain. Reviewed SDK source is already on
main at 62c8bbe. Unfinished route diagnostics are saved/pushed only to the feature
branch at a2a67b2. The final focused run has 16/16 API26 positives and 15/16
API37 positives with a retained phone-draft Cancel/keyboard viewport failure.
This does not qualify a newer stable APK. Beta.9/code114 remains publicly
downloadable; fresh anonymous production APK/checksum downloads verify.
No implementation or deployment continues while paused.

[Complete paused inventory and release status](audits/2026-11-15/PAUSED_REVIEW.md).

## 13 November 2026 - goal active; four acceptance priorities explicit

The owner resumed the existing full audit goal. Its explicit priorities are
API26 Demo failure investigation, upstream compatibility/shutdown review,
real project/workspace/worker/automation/integration acceptance, and final
production upgrade/release checks. Beta.9 preview availability is complete;
incomplete acceptance stays open. All original audit requirements remain.

Five unchanged source1180 Milestone03 class trials pass15 original native
methods on a fresh owned API26 emulator under the original CI settings.
They do not reproduce or fix the retained hosted failure. One original598-case
shard reproduction is running with all outcomes retained. No app/test assertion,
SDK source, live Pi/model/credential or user-phone data is changed.

[Resumed criteria and exact baseline scope](contracts/2026-11-13-resumed-acceptance.md).

## 13 November 2026 - beta.9 preview published; full audit remains paused

At the owner's request, beta.9/code114 is public as an experimental prerelease
from exact APK source0ee08e3 in main history. Both original-key APKs and all six
assets verify through anonymous public downloads and GitHub SHA-256 metadata.
Production APK:71,052,938 bytes; debug:92,608,818. Checksums, certificate,
183-component runtime SBOM and honest source/validation provenance are attached.
Stable1.0.0 is unchanged. Use the production APK to update the normal app without
uninstalling; Include preview releases enables in-app discovery.

The source's complete standard Android gate and seven selected debug-phone
native positives retain their exact scopes. Upstream compatibility inspection,
final exact-production-phone upgrade/live/offline acceptance and the full
original audit remain incomplete. No failed result/baseline/source guard is
waived. This release-only request does not resume the wider paused goal.
Earlier entries below describe their historical publication/candidate states.

[Download, exact source and remaining checks](contracts/2026-11-13-beta9-public-preview.md).

## 13 November 2026 - current check complete; owner-requested pause

The final actually offline cancellation/recovery method passes in27.984 s:
Stop during thinking and visible streaming, exact recovery, coroutine stop,
overflow refusal, unload/reload and retained original short-limit probes.
Seven selected native methods have positive evidence on the unchanged source0ee
debug app across identified companions; this is not the full twelve-method
external gate. The latest companion source6034/cdb0570164ff compiles and signs
with the original key. App code/defaults/caps are unchanged. Both app APKs,
models, UIDs and core rows are retained; only WorkManager's force-stop timestamp
changes. Exact private SQLite copies are removed and original networking is
restored. No phone test/model CLI/local build remains active.

Source0ee's complete1,135 API26/1,136 API37 standard gate remains accepted.
Source1180 has a retained one-case API26 Demo clarification failure, so its
complete gate fails. Source6034 Android CI is in progress at observation,
compatibility fails and worker CI passes; pending runs are not acceptance.
Beta.8 remains published and beta.9/code114 remains unpublished. Full upstream,
live project/worker/integration, phone and final-release audit rows stay open.
Work stops after this checkpoint at the owner's request; resume only on request.

[Paused evaluation and remaining work](audits/2026-11-13/PAUSED_REVIEW.md).

Earlier sections retain their original source/time scope.


## 13 November 2026 - helper passes; thinking-aware cancellation pending

The unchanged source0ee debug app with the source1180 companion passes the
actually offline six-topic helper/Chinese method (23.968 s). Six selected
current-app native methods now have positive evidence; generation still fails
because its fixture waits for visible output before requesting Stop. Exact
controls show the long-list request emits no answer in512 tokens. A test-only
correction checks Stop during thinking and a separate measured visible stream;
new compilation/physical acceptance is pending. Product code/defaults/caps and
old failures are preserved. The companion update retains23/23 metadata files,
both models, UIDs and both app APKs. Original networking is fully restored;
post-test retention remains separate.

Source0ee's complete standard emulator gate is independently reproduced from
five hash-verified artifacts:1,135 API26/1,136 API37 unique cases, no missing,
duplicate, failed or skipped cases, exact source/APK binding and hosted-summary
match. Five classes/twelve external methods stay outside this gate. New fixture
source needs its own CI. Stable40/inspected-main101 semantic reviews and the
entire original audit/final signed-release scope remain open. Beta.8 remains
published; beta.9/code114 remains unpublished.

[Exact checkpoint and limits](contracts/2026-11-13-thinking-cancellation.md).

As of 13 November 2026. This describes `main`; beta.9/code114 is published
as an experimental preview with incomplete checks disclosed. Beta.8/code111
and stable1.0.0 retain their own release notes. Implementation, fixture acceptance, live-system acceptance and
release inclusion are separate. The [latest real-source startup and complete
hosted evidence](contracts/2026-11-12-native-loader-startup.md) retains its exact
source scope; newer final-head and live release gates remain open. [Release status and figures](../README.md).

| Feature | Current main implementation | Validation or remaining boundary |
| --- | --- | --- |
| Remote chat | Authenticated capability discovery; Runs/session streams; explicit compatibility fallback; image input/history/share support | Supported routes/toolsets vary by server; exact native run outcomes and uncertain effects retain their receipts |
| Existing conversations | Profile-scoped search/paging/history; local pin/hide; supported API-owned rename/delete and controls | Earlier phone upgrade/history/live reply verified; other-origin write ownership stays with its original interface |
| Canonical viewer | Read-only canonical conversation browsing and separately reviewed native attachment/resume | [Viewer](contracts/2026-11-08-canonical-viewer.md); [current-stable46/13 component flows](contracts/2026-11-12-current-stable-authority.md); [31-case native workspace Review regression](contracts/2026-11-12-native-workspace-review.md); fresh full CI and production actor/profile/recovery acceptance remain open |
| Hosted rooms | Explicit read-only room inventory/history browsing | [Room contract](contracts/2026-11-08-hosted-rooms.md); [20 actual native-owner read checks](contracts/2026-11-12-native-owner-room-reads.md); HTTP/Pi and forwarding/membership/grants/delivery remain in the audit |
| Serving models | Verified serving identity, freshness/errors, server default and requested/session model shown separately; Automatic for new turns; reasoning/service presets | Live owner setup was exercised; model choices do not load/evict server weights by themselves |
| Phone inference | Optional CPU-native LFM3 text chat, streaming, cancellation, context limits, load/unload/delete and model-bound local history | Fresh code114 garden/metadata/Qwen/switch/import pass; helper/generation combined cases fail at short completion limits; measured test-only follow-up and final release acceptance remain |
| Model management | Pinned LFM3 download in beta.9, with offline comparison and separate pinned LFM3/Qwen downloads on the development branch. Explicit resume/discard, Android picker import, hash/size/licence/template checks and private atomic installation | Eight metadata architecture names, not eight universally supported model families; real HTTPS cancel/discard and full foreground resume have physical passes; earlier failures remain |
| Setup helper | Static guide plus six topics; model selects eligible IDs and UI renders exact versioned English/Chinese/pinyin sources | All six topics have physical native evidence; selected redacted observations require opt-in; no settings/tool/approval execution |
| Local/remote handoff | Review a new unsent text-only question into a separate phone draft; review local advice before copying | Credentials, remote history, images, approvals and attempted/unknown work are excluded; sending remains explicit |
| Stored projects | Reviewed inventory/details and create/edit/archive/restore/delete/active-pointer controls; project-conversation navigation | Owner confirmed stored project details; metadata does not establish worker identity, a mounted root or permission to execute |
| Workspace files | Optional enrolled Windows read provider, protected local pipe and coordinator source | Native component 66-case gate passes; real Pi coordinator remains intermittently unavailable; native HTTP/WS and Android file browser/NAS acceptance remain open |
| Host Kanban | Board/task inspection, comments/dependencies/events/attachment metadata, reviewed task/board effects and overrides | Worker controls, real-server integration and richer attachment/transfer behavior remain in the audit |
| Providers | Curated/plugin provider catalog, device-code accounts, credential pools, fallback chains and custom endpoints with separate probe review | Native management sign-in required; live provider combinations and further configuration controls remain under audit |
| MCPs/plugins/skills/channels | Advertised management surfaces and exact-value reviewed supported effects | Update policies/bundles, pairing/webhooks and representative real integrations remain under audit |
| Automation | Opt-in advertised scheduled-job reads/controls, profile-partitioned cached snapshots and durable mutation receipts | Advanced execution/results/logging, owner rooms and supported goal/heartbeat/loop control remain in the audit |
| Phone tasks | Local notes/search/filters, priority/due date and reviewed bounded JSON export/import | Independent of host Kanban and Hermes jobs; no credentials/conversations in task export |
| Voice | Foreground Android speech/TTS, language/speed/stop and explicit online-service choices | Owner phone lacks offline recognition; read-aloud/stop confirmed separately; Bluetooth/audio/background checks remain |
| Notifications/widget | Opt-in private task/run monitoring, action requests and task-count widget | Best-effort WorkManager scheduling; precise targeting, multiple connections and reboot/battery behavior remain in the audit |
| Interface | Five palettes, original animated pixel scenery, multilingual native text, reduced motion, large text and phone/tablet navigation | Candidate API26 local-AI UI 10/10 passes; [captures](screenshots.md) identify historical/current synthetic views |
| App updates | Public GitHub checks, preview opt-in, release review, verified private APK download and Android confirmation | Package/version/current signer/checksum guards and active-work blocking; production upgrade/live reads verify; native output correction and publication remain release gates |

## Model observations and figures

The physical tests use an ARM64 Android 17/API37 phone. All six cases run with
Airplane mode on, Wi-Fi actually disabled and no default network, then normal
networking is restored. They use an earlier original-debug-key candidate; they
retain their original scope. Production beta.9 upgrade/live reads now verify;
its separate offline generation exposes a reasoning-marker/repetition defect.

| File or observation | Result |
| --- | --- |
| LFM3-1.7B QAD Q4_0 | 1,049,615,680 bytes; SHA-256 `43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452` |
| Qwen2.5-0.5B-Instruct Q4_K_M | 491,400,032 bytes; SHA-256 `74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db` |
| Three physical imports | 649, 685 and 1,438 ms |
| Highest observed VmHWM | 2,608,447,488 bytes (2.43 GiB); short USB-charging observations, not minimum RAM or a complete peak/endurance benchmark |
| Last built code114 APKs | Clean0ee08e3 production71,052,938 bytes; original-key debug92,608,818 bytes; test7,912,059 bytes; unpublished; no model weights bundled |
| Candidate JVM/lint | 1,011 cases / 97 reports; no failures/errors/skips; lint 0 errors, 51 debug/50 release warnings |
| Physical lifecycle | Two original cold/post-reboot cases pass, 2.849/1.856s JUnit; one approved normal restart with no automatic load/replay and original data retained. Intentional preparation is not a positive test; earlier emulator boot remains unverified |
| Keyboard CI preparation | Both reviewed fresh-tip/already-clear native states pass, plus four unchanged focused API26 methods/six exact native taps; full hosted union remains separate |
| Earlier candidate native local-AI UI | API26: 10 distinct positive cases, no skips/failures |
| Latest complete standard gate | Sourceb599e88: API26 1,135 and API37 1,136 complete distinct cases; historical pre-correction coverage; corrected native source needs fresh checks |
| Current transfer gate | Physical cancel/discard pass; full foreground phone resume/hash/install passes in 27,010 ms; earlier frozen-phone/emulator timeouts and their partials remain |
| Stable native-auth fixture | 87 distinct real-source auth/loader/start-entry cases,55 critical source guards and949 loaded module hashes; synthetic identity/peer/downstream, not live Pi/TLS/full canonical socket |
| Local runtime inventory | Schema-valid CycloneDX1.6:150 Maven components,95 verified inputs,32 packaged native files and pinned native source; release assets remain local/unpublished |
| Advisory query | 150 resolved Maven versions, zero known matching OSV advisories on 13 November; pinned native commit query also returned none, with known-indexed coverage limits |

Import numbers are individual observations, not a model/storage performance
promise. No exact sustained token throughput or battery endurance is claimed for
these final-source batches. Generic GGUF admission does not establish licence,
publisher, native compatibility or safe memory requirements on another phone.

[Fresh signed candidate](contracts/2026-11-12-reviewed-main-beta9-candidate.md) · [Physical evidence](contracts/2026-11-12-physical-offline-model-acceptance.md) ·
[Physical restart retention](contracts/2026-11-12-physical-restart-retention.md) · [Both keyboard states](contracts/2026-11-12-ready-keyboard.md) · [Earlier emulator cold recovery](contracts/2026-11-12-native-cold-recovery.md) · [Full foreground phone download](contracts/2026-11-12-foreground-model-download.md) · [Cancellation/build evidence](contracts/2026-11-12-download-cancellation.md) · [Earlier candidate evidence](contracts/2026-11-12-uncompressed-dex-candidate.md) ·
[On-device usage](ON_DEVICE_AI.md) · [Full audit](AUDIT_EXECUTION_PLAN.md).


Current physical follow-up: five isolated code114 offline cases pass, including the garden fix and both model families. Two combined completion cases remain failed at short total-token limits; the test-only correction preserves those probes and needs a fresh companion. Owner rows/models are retained with framework bookkeeping reconciled. [Current exact scope](contracts/2026-11-13-natural-output-phone.md).
