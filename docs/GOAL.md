# Signal Grove goal

**P0 · 16 December 2026.** Replace Discord for everyday private messaging with Hermes and Kat in the main Android app. [Beta.20](releases/1.1.0-beta.20.md) is an experimental preview. All 18 implementation tasks passed in isolation. On the Xiaomi, one prompt and one answer survived reopening the original chat after process loss. Live P0 acceptance remains open.

**[Copy the current goal](P0_NEXT_GOAL.md)** · [Remaining work in order](P0_IMPLEMENTATION_PLAN.md#remaining-work-after-beta20) · [Physical evidence](VALIDATION.md#beta20-on-xiaomi)

Start with Xiaomi sign-in, network recovery and finding the newest reply. Then prove reliable conversation handoff, prepare a separately approved host rollout, and verify two-way media, activity, private alerts, approvals and scheduled receipts. Keep credentials, private content and execution scope protected. Implement each group first, then validate, commit and push it. Respect the weekly stop at 50% remaining. Preserve existing connections, local AI, history and signing identity. Pause for review after the accepted preview. Defer new offline AI features and stable promotion.

## P0 — Private two-way Hermes messaging

Make Signal Grove the private inbox for the owner's AI models. Complete
this before the stable release work below.

1. **Conversation continuity** — keep [the same Hermes conversation usable](PRIVATE_MESSAGING_P0.md#worker-independent-messaging)
   when either or both Windows workers are offline. Prove one phone message,
   one reply and one receipt without starting, moving or replaying project work.
2. Let Hermes initiate messages from approved jobs or events. Route them
   to the correct chat, show unread and sync status, and recover missed
   messages in order without duplicates.
3. Deliver pictures, videos, links and playable voice notes in chat.
   Scope media access to the authenticated profile and conversation.
   Give users control over local retention.
4. Use self-hosted message delivery, encrypted transport and local or
   self-hosted inference. Keep chat and media on owner-controlled
   infrastructure. Show generic lock-screen alerts that open the
   exact conversation after unlock.
5. Prove replies, Hermes-initiated delivery, each media type,
   lock-screen alerts, reconnect recovery and profile isolation on
   the Xiaomi over Wi-Fi and mobile data.

[Current evidence and next decision](PRIVATE_MESSAGING_P0.md#next-live-decision).

### Live request activity

Show a text activity card in the original private conversation for each
request. Acknowledge receipt on the phone promptly and show when Hermes-Pi
accepts the request. Report confirmed steps such as safe tool names and short
descriptions, reply preparation, voice generation and delivery when the
source reports them. Show page counts when the tool actually provides them.
Keep the normal final reply and configured p239 voice delivery.

Show elapsed time and the timestamp of the last confirmed activity. Use
separate, run-bound heartbeats with a bounded freshness threshold so users
can distinguish waiting for the gateway or first claim, a worker that stops
reporting, and recovery of the same run.

Persist ordered events and run state on the server. Preserve stable IDs
and resume after the last recorded event when the conversation is reopened,
reconnected or viewed from another authorized device. Keep the payload
suitable for the private owner conversation and reusable by future clients.

Verify a long real read, a delay before the gateway starts work, and a
mid-run reconnect or device switch. The original run must be able to finish
and deliver exactly one final reply without asking the owner to submit the
prompt again.

## Deferred scope · 27 November 2026

Execute the Signal Grove follow-up from the 27 November product and release audit. Work in the order below, commit and push tested chunks, and record evidence against each acceptance check.

1. Restore release and compatibility gates. Reconcile the exact Android test inventory, including Qwen task extraction and the prepared OCR, speech and Airplane-mode fixtures. Preserve all assertions. Pass the full hosted Android 8 and 17 matrix. Review the current stable Hermes and upstream main contracts, including moved source modules, admission, history, approvals, scheduler receipts and shutdown recovery. Exercise reconnect and recovery without duplicate execution.

2. Make Today a reliable Hermes action inbox. Discover pending approvals for the active authenticated profile, including ones started on another client. Route every item to its exact connection, profile, session, run and request as applicable. Explain cached, unsupported and busy states. Verify older-run links, profile switches and disconnect/reconnect. Accept or deny only the reviewed request.

3. Give users control of offline workspace data. Add capture editing, archiving and deletion, notebook rename and deletion, and reviewed encrypted export and restore for selected workspace data. Preserve or explain the impact on task links and citations. Verify offline use, process restart, cancelled operations, wrong passphrases and ID conflicts. Improve prompt budgeting and source selection while keeping LFM3 at the verified 4K production limit. Check the real Xiaomi microphone workflow and offline permission recovery.

4. Prove the live Pi-to-Windows workflow. From Signal Grove, continue a shared Hermes conversation, attach an authorized workspace, and verify the exact worker and checkout. Verify Allow once and Deny against their expected outcomes. Execute one approved scheduled occurrence, disconnect and recover the original receipt without replay. Verify that a live notebook handoff sends the reviewed excerpts and links the reply to its notebook. Keep production changes inside the existing approval boundaries.

5. Extend the verified workflows. Provide scoped scheduler results and bounded logs with timezone and catch-up checks. Verify a real Kanban transition and override, room paging and scoped delivery, and representative MCP and messaging integrations. Check exact notification routing, denied permissions, reboot and battery behavior. Test the affected flows with TalkBack, 200% text, compact widths, keyboard and reduced motion.

6. Qualify the next GitHub release. Run the complete exact-source Android matrix, review dependencies and permissions, and build with the original package and signing identity. Verify the Xiaomi upgrade from beta.16 retains its connection, history, tasks and existing offline data. Verify updater discovery and installation. Prepare the signed APK, checksums, SBOM, release notes and validation evidence.

Keep the authoritative source on N: and all temporary work, builds, models and emulator data on E:. Keep screenshot OCR and short voice transcription with their dedicated offline engines. Conclude with an audit of verified outcomes and explicit remaining blockers.

## Archived scope · 25 November 2026

Complete these three milestones, then stop implementation for an audit with the owner.

1. **Release beta.12.** Finish version code 117. Pass the full Android 8 and 17 suites on the exact release source and validate it on `main`. Sign with the original production key. Verify the Xiaomi in-place upgrade, retained data and Hermes connection, and the updater. Publish the verified APK, checksums, public signing certificate, reviewed SBOM and provenance. Verify the public download and return the direct APK link.
2. **Prove the live Pi-to-Windows workflow.** Verify authenticated workspace attachment from the phone, exact worker and workspace attribution, and approval decisions. Verify one approved scheduled run executes once. After reconnect, recover its original receipt without replaying it.
3. **Finish the wider audit.** Verify upstream Hermes compatibility and shutdown recovery, integrations, Kanban, rooms, notifications, accessibility and physical offline operation. Run representative LFM3 tests above 4K on the Xiaomi. Keep the production limit at 4K until larger contexts pass.

Commit and push tested chunks. The [current project state](../PROJECT_STATE.md) records the next gate. The following dated entries record earlier scope and decisions for the audit.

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

[Exact evidence](contracts/2026-11-18-ui-readiness-and-phone-draft-viewport.md).

Complete the existing Signal Grove/Hermes audit in tested, regularly committed and pushed chunks, retaining every unresolved requirement in docs/AUDIT_EXECUTION_PLAN.md and preserving current data, package/signing identity, TLS/authentication, profile isolation, approvals and exact no-replay recovery.

Priority extension authorized 10 November 2026: first test LiquidAI LFM3-1.7B QAD Q4_0 on the owner's actual Android phone, verifying source/hash/native compatibility, offline generation, memory, latency/throughput, cancellation/lifecycle and bounded thermal/battery observations. Then implement optional native offline chat with separate local/server identity and history, explicit opt-in fallback for new unsent messages only, and reviewed handoff back to Hermes. Implement user-controlled verified model downloads/import, compatible architecture/chat-template checks, licence/storage/context and load/unload/delete management. Implement an offline onboarding/troubleshooting helper grounded in versioned setup documentation and redacted observed diagnostics; keep credentials out of model context and all actions behind existing review/approval controls.

Validate applicable unit/policy/native checks plus representative emulator and physical-device behavior. Preserve failed/unknown outcomes and original phone connection/history data. Update requirements, state and validation evidence and commit/push coherent tested chunks. Keep source in N:/Projects/Project_Agentic/hermes_mobile_app and all tools, model downloads, caches, scratch, builds and private evidence on E:. The full original audit, real Hermes/project/worker/automation/integration, security and signed-release acceptance remains required. Local chat does not close remote audit requirements. Do not add silent retries, credential transfer, public service exposure, server model changes or automatic cloud fallback. Continue until the full agreed scope is verified or genuinely blocked.

APK delivery explicitly requested 12 November 2026: after the applicable release checks pass, publish the exact-source, original-production-key signed APK as a public versioned GitHub Release asset so the owner can download and update directly on the phone. Preserve the production package/signing identity, increase the Android version code, and retain the updater-compatible `hermes-agent-mobile-<version>.apk` filename convention. Include release notes, SHA256SUMS, the public signing certificate and reviewed SBOM/provenance; keep model weights and credentials out of the APK/release. Verify the public download matches the reviewed APK hash and confirm an in-place upgrade retains the saved Hermes connection/history and applicable local data. Return the direct APK download link. A source push or a temporary CI artifact alone does not fulfil this delivery requirement. Existing publication authorization covers this release; do not request it again.

## Planning extension - 16 November 2026

Add the ten planned offline-LLM packages OF-01 through OF-10 from
[ON_DEVICE_AI_BACKLOG](ON_DEVICE_AI_BACKLOG.md) to the remaining scope:
daily chat editing/regeneration/branching, history organization/portability,
visible context limits, supported performance presets, guided model management,
reliable transfers, local-document Q&A, writing actions, opt-in personal context
and compatible offline voice/guided help. The backlog defines staged acceptance
and preserves all existing boundaries and failures.

The goal stays **paused**; implementation resumes only when requested.
This extension replaces none of the full original audit, Hermes integration,
offline-model, phone, security or signed-release acceptance requirements.

## Owner-requested pause - 15 November 2026

The full goal is **paused**. All four acceptance priorities and every original
audit/local-AI/release requirement remain. Reviewed SDK source is already on
main at 62c8bbe. Unfinished route diagnostics are saved/pushed only to the feature
branch at a2a67b2. The final focused run has 16/16 API26 positives and 15/16
API37 positives with a retained phone-draft Cancel/keyboard viewport failure.
This does not qualify a newer stable APK. Beta.9/code114 remains publicly
downloadable; fresh anonymous production APK/checksum downloads verify.
No implementation or deployment continues while paused.

[Completed/incomplete inventory](audits/2026-11-15/PAUSED_REVIEW.md).

Resume only when requested. Historical progress entries below retain their
original dates and do not override this current paused state.

## Explicit acceptance priorities resumed 13 November 2026

The owner resumed the existing goal and explicitly retained these four tasks.
They add concrete acceptance detail to the full objective above; they replace
none of the original audit, local-AI, security or delivery requirements.

1. **Investigate the API26 Demo UI failure.** Reconcile the retained source1180
   `Milestone03Test.demoClarificationChoiceIsReviewedBeforeSubmission` failure
   with its original raw log/state and later passing runs. Reproduce the
   relevant transition, fix its actual cause and preserve explicit review/
   submission assertions. Verify focused native behavior and complete standard
   coverage for the final source. Do not waive, hide or blindly retry failures.
2. **Complete upstream Hermes compatibility and shutdown review.** Review exact
   used-handler/dependency changes on supported pinned stable/prior and inspected
   main sources. Resolve and validate the observed SDK shutdown-cleanup ordering
   issue through supported lifecycle behavior. Keep immutable sources and every
   earlier warning/failure; no baseline reset or callback suppression to pass.
3. **Finish real project/workspace/worker, automation and integration acceptance.**
   Verify explicit chat/workspace adoption, owner/worker identity, registered
   roots, repository/folder/file/NAS access and reviewed dispatch boundaries on
   the correct host. Complete the remaining Kanban, jobs, rooms/grants/delivery,
   plugin/channel/configuration and recovery checks in the original ledger.
   Actual authenticated effects/outcomes and exact receipts are required;
   metadata, an ACK or a live gateway alone is not execution proof.
4. **Complete final production upgrade and release checks.** Beta.9's six public
   assets and anonymous download hashes already verify; publication does not
   close final acceptance. Verify the exact original-key production APK's
   in-place phone upgrade, UID/signing/schema retention, saved Hermes connection,
   current chats/projects and applicable local models/history. Finish live and
   offline, lifecycle/device and exact-source CI/compatibility acceptance, then
   reconcile release assets, notes, README and support evidence. Any subsequent
   published update needs the correct higher version code and matching signer.

Continue in tested chunks with regular commits/pushes to main. Preserve user data,
unknown work and every original requirement. Source stays in its authoritative
root; tools, temporary material and private evidence stay on E:. The owner-approved
HTTP auth source is unchanged and does not authorize Pi deployment, grants or
restart. Existing Windows read-client commissioning remains separate.

The dormant protected operator binding passes 493 portable cases. The exact LF
source at 058d8c0 has independently verified 8 Linux native policy cases, 72 Windows
native provider cases and 119 CI protocol cases (a subset of the portable suite).
Both original ZIP digests, raw positive finishes and all 24 native source-file
hashes match exact committed bytes. Initial CRLF-only evidence and verifier/
download failures are retained; no checksum rule was weakened. No policy, grant,
Pi service, credential, model or APK changed.

Fresh read-only observations verify all 79 selected maintained Pi source paths,
current authority/service/stamp identity and the existing one-project Windows
read enrollment with eight completed receipts. A private nine-file overlay draft
is staged on the execution host; it is not a full generation or deployment.
All six policy ancestors were observed: two existing directories are 0775, so
the strict protected reader refuses. Both proposed 0755 changes require review;
no permission, policy, grant, service, model, credential or APK changed.

A complete private Pi source candidate is reconstructed and verified: all 23,586
original upstream paths remain; 23,627 runtime source files contain only 89
declared maintained/workspace/PM input changes. Its 61 clean ContextGraph source
files preserve version 0.8.1 and the locked PyYAML 6.0.3 requirement. The existing
18 native authority outcomes/24 behavior assertions pass on actual Windows,
with four synthetic routes and empty admission/worker/conversation tables.

The 92,827,561-byte private packet has all 23,691 members hash-verified. It is
source, not a built ARM64 environment. Current Pi PM input/facts, aarch64 identity,
unused destination and free space verify read-only. The exact isolated native
staging/PM plan is ready for separate approval; no Pi file, live policy/grant,
ancestor permission, service, model, credential or APK has changed.

The owner approved isolated Pi staging/PM/native checks. The exact private packet
is staged with all 23,691 members verified. Standard 0644/0755 new source modes
retain all 124 Git executable bits; existing parent modes remain 0775. The initial
header-mode refusal was reconciled before extraction (zero source files), and
the received packet was reused without retransmission. Its receipt is retained.

Native Linux/aarch64 PM lock/sync succeeds with only the exact local vendor-path
rebase; the complete remaining dependency/artifact graph is equal. Actual Python
3.14.9, ContextGraph 0.8.1 and PyYAML 6.0.3 load in the new isolated generation.
Truthful local/dirty/external provenance is written there. All 18 constructor
outcomes/24 behavior assertions pass on the actual Pi with four synthetic routes,
no network/execution and empty admission/worker/session/message tables. The first
pre-case missing-parent fixture failure is retained; a fresh fixture passes.

Independent postcheck retains live gateway/serve identity, old stamp/PM facts,
all 79 selected live source paths and existing parent modes. The live extension
and policy remain absent; no live switch, grant, model, credential or APK change.

Next: Finish isolated native HTTP/ticket transport and canonical platform coverage
against the staged generation before preparing the exact activation transaction.
Keep the public pristine-SDK probes and all old assertions/failures; use approved
scratch boundaries and no automatic replay. The two group-write prerequisites,
real protected-policy positive, launchers/unit/source references, independent
chat/execution adoption, verified encrypted recovery/current idle and separate
exact live-activation approval remain. After activation, verify actual native
HTTPS/Android/worker content and the full original integration/release scope.

The original four priorities/full audit stay active: forty stable findings/main
review, pristine shutdown, original API26 causes, real integration/automation,
doctor/graph, external-model/final-source/physical-phone and production upgrade/
release acceptance remain. Native policy fixture success does not close those
requirements. See [the current contract](contracts/2026-11-14-protected-operator-policy.md).

[Current Pi preflight and private proposal](contracts/2026-11-14-pi-policy-preflight.md).

[Complete maintained source and native staging review](contracts/2026-11-14-maintained-pi-source-candidate.md).

[Actual native ARM64 staging and outstanding activation gates](contracts/2026-11-14-native-arm64-staged-candidate.md).


## 14 November progress - canonical POSIX file closed, full goal active

The exact stable3b canonical plugin-RPC file is now accepted on real Linux:
six raw positive cases, no skips/failures, no retry, original artifact verified
and all 23,586 source hashes matched independently to pinned Git blobs. Both
pre-test CI failures remain. The portable suite passes 501 tests; Android
ed2c996's full standard 1,141/1,142 cases and the approved Pi PM/side-test/native-18
evidence retain their exact scopes. All four priorities and original requirements
above remain. Continue the isolated actual Pi HTTP/ticket fixture next; no live
activation, permission/grant, model, credential or APK change is authorized by
this milestone. See [accepted evidence](contracts/2026-11-14-canonical-linux-and-device-gates.md).


## 14 November progress - real Pi HTTP core, lifecycle still open

All 16 coordinator outcomes and the 50-assertion native/HTTP owner flow now run
on actual Pi ARM64 with zero fence refusals, exact receipts and independently
verified source/stores/live conservation. The child exits 0; supervisor exit 2
retains the genuine atexit heartbeat/database warning. Earlier fixture refusals
remain. This closes the staged core-transport prerequisite only; all four
priorities and original requirements above remain. Next is the separate full
maintained derivative/native test of the existing two-file lifecycle candidate.
No activation, live policy/grant, existing permission, model, credential or APK
change is approved by this result. [Evidence](contracts/2026-11-14-actual-pi-owner-http.md).


## 14 November progress - maintained lifecycle derivative prepared

The new default-off tool admits only exact reviewed snapshots and the existing
two lifecycle deltas. The full maintained Pi copy verifies 23,628 files/modes
and 124 executable identities, preserving its custom database, dependency/stamp
bytes and relative tool path. All 513 portable cases pass. Failed mode/suite/
helper-gate attempts remain. Finish native helper, owner finite-exit, held-writer
and applicable canonical gates next; no activation is approved. All four
priorities and every original requirement above remain. [Source proof](contracts/2026-11-14-snapshot-heartbeat-preparer.md).


## 14 November progress - maintained candidate native cleanup verified

The reviewed two-file derivative independently passes actual Pi eight-helper,
normal owner and held-SQLite owner finite gates. Owner children/supervisors exit
0/0 with zero target reopen warnings/fence refusals; both profile DBs stay open
during the held writer and close only after drainage. Exact sources/modes,
module IDs, cleared heartbeats, receipts and unchanged live state verify. The
old base warning/failures stay intact. Source 05326e5 passes 513 portable and 15
runtime-model cases on hosted Linux. Next: the six canonical SDK files paired
on Linux, then final app-environment and exact separate activation review.
All four priorities and every original requirement remain; no live cutover is
approved. [Native proof and scope](contracts/2026-11-14-maintained-heartbeat-native.md).


## 14 November progress - paired Linux shutdown gate ready

The six-file/50-case canonical paired workflow and strict raw-evidence checks
are implemented. All 529 portable checks pass; actual hosted execution and
independent archive/case/source reconciliation remain next. The original
four priorities, entire objective and all unresolved audit rows stay active.
Then validate the final app environment before the separate live activation
review. [Gate scope](contracts/2026-11-14-paired-canonical-shutdown.md).


## 14 November progress - first paired raw positives, strict output correction

Both first Linux cohorts independently have the exact 50 raw positives but
remain rejected at the missing SDK adapter-guard output admission. The corrected
gate admits only the exact fingerprint/clean result, retaining all assertions
and full refusal observations. All 532 portable checks pass. Fresh paired
source-after and app-runtime acceptance remain next; all four priorities and
the full original objective stay active. No live activation is approved.


## 14 November progress - paired Linux and native app dependency gates accepted

Exact raw artifacts verify the same 50 canonical cases in both Linux cohorts,
all source/native modes and no retries/skips/errors. Hosted c6077892 passes
532 portable and 15 runtime-model cases. The actual Pi app dependency runtime
has no pytest and passes native owner/finite cleanup with 0/0 exits, verified
1,413 modules, cleared heartbeats and preserved source/stores/live state.
All failures stay intact. Next: inspect supported PM derivative source binding
and prepare the exact reversible activation review. No live activation is
approved. All four original priorities and every unresolved audit row remain.
[Native app scope](contracts/2026-11-14-native-app-environment.md).


## 14 November progress - explicit staged source/store binding required

Native read-only PM preflight finds a CWD-sensitive relative tools stamp and
an absent source-keyed environment for the lifecycle sibling. The new source-only
metadata preparer passes 544 portable cases; its fresh native materialization,
own supported PM facts and actual entry/runtime gates remain next. Every prior
gate/failure and all four original priorities remain. No live change is approved.
[Binding scope](contracts/2026-11-14-runtime-source-binding.md).


## 14 November progress - own source PM and bootstrap identity verified

The explicit-store source passes full native source/modes and multi-CWD checks.
Its own PM app facts/readiness/dependencies and two explicit-home supported
bootstrap commands verify, with no pytest and preserved old facts/live state.
The failed wrapper's shell-stamp assumption remains; sync is not replayed.
Hosted 9b7568db passes 544 portable and 15 runtime-model cases. Next: full native
owner/control/cleanup on this exact source, then concrete service/profile/policy/
permission/recovery review. Full gateway/HTTP/phone activation and every original
priority remain open; no live cutover is approved.
[Source binding proof](contracts/2026-11-14-runtime-source-binding.md).


## 14 November progress - exact bound-source native owner accepted

The existing native owner/control/cleanup fixture passes on the exact explicit-
store source and its own PM app environment: 0/0 exits, no pytest, closed DBs,
cleared heartbeats and independently verified 1,413 modules/source/modes/stores/
facts/live conservation. All fixture methods/assertions and old failures remain.
Effective units require start/stop/cleanup and both wrappers reviewed together.
Next: supported published-launcher/home behavior, then the complete reversible
live review. HTTP/worker/phone and every original priority remain; no cutover
is approved. [Native scope](contracts/2026-11-14-bound-source-native-owner.md).


## 14 November progress - real published launcher exercised

The unchanged SDK publishes the exact source/store-bound shell launcher, ignoring
transient publication overrides. Its actual owner-home invocation exits zero;
the unprepared fixture home exits one with the SDK dependency refusal. A wrapper
expecting an internal exception name fails and is retained; raw logs/statuses
are reviewed without replay. All 23,628 input hashes/native modes and 12 retained
native caches verify independently. The new read-only output verifier recompiles
each cache from reviewed input without executing it; source-only preparation and
protected policy checks stay strict. Twenty new counterexamples pass on actual
Pi with no skips. Windows runs 564 portable cases, with three POSIX-only skips.
Live home has no new source-keyed PM facts; prepared borrowed-home PM/startup is
next. All prior failures, four priorities and every unresolved requirement remain.
No live activation, production home, grant, mode, model, credential or APK change.
[Exact gate and limits](contracts/2026-11-14-published-launcher-inventory.md).


## 14 November progress - prepared home and fresh upstream evidence

Supported PM provisions a fresh borrowed fixture home; its receipt/currentness
and exact facts are verified. A wrapper's DEVNULL fence refusal occurs before
child creation and is retained. Without repeating PM sync or weakening the
fence, the first actual saved-launcher child uses staged empty stdin, exits zero
and reports that home's exact PM facts/source/dependency path. Native Python
3.14.9/ContextGraph 0.8.1/PyYAML 6.0.3 and absence of pytest verify. Independent
raw/source/cache/live checks pass: 23,628 inputs, 29 separate native caches,
unchanged old/new owner facts/services/permissions and all owned processes gone.

Hosted cc894824 passes 564 portable and 15 runtime-model cases with no skips;
pinned registry/sidecar and Windows worker jobs pass. Android is pending at this
observation. Fresh upstream reports stay red: 40 stable and 144 main used-handler
changes require review, with all baselines/guards unchanged. These are review
findings, not a count of proven defects. The full goal/all four priorities remain.
Next: complete exact production home/PM, both effective command chains, protected
policy/permissions, idle and encrypted recovery/rollback review before any live
approval. No live service/home/credential/model/grant/mode or APK change.
[Evidence and unchanged full scope](contracts/2026-11-14-published-launcher-inventory.md).


## 14 November progress - concrete isolated command/unit packet

A review-only renderer produces the complete start/stop/post-stop/serve/client
chain with no activation capability. Its 12 cases pass on actual Pi; all three
shell syntax checks and real systemd verification pass. Windows runs 576 portable
cases with three POSIX-only skips. Independent raw/source/helper provenance
checks verify every 23,628 input and 29 cache files; old facts/units/permissions
remain. Seven named 0775 ancestry prerequisites are observed, not changed.

The last backup unit failure is retained. Existing full/supplement receipts and
four current private assets reconcile with local encrypted checksums, without
any new backup/upload/cleanup. Current worker source differs only by its maintained
passive observer additions; six observer tests and fresh no-request enrollment
preflight pass. Workspace provider/daemon, one old fixture grant and eight completed
receipts remain. Original preflight/partial-review/weak helper-guard observations
are retained; the separate complete provenance check supplies the missing proof.

Next: exact private policy, actual isolated stop-helper cgroup proof and complete
bounded transaction/rollback review before separate live approval. No canonical
PM, mode, policy/grant, link, unit, model, credential or APK change occurs. All
four original priorities and every unresolved goal/acceptance row stay active.
[Evidence and unchanged full scope](contracts/2026-11-14-runtime-cutover-packet.md).

## 14 November 2026 - real systemd stop helpers and private policy validation

The actual Pi user manager's isolated unit passes unchanged SDK stop-marker and
cleanup commands with native CLD_EXITED/status 0. Exact PID/start ticks, planned
marker, exclusive cgroup and two sentinel deaths verify; the unit/cgroup/processes
are gone. Independent raw recovery authenticates source, fixture and all five
verifiers, all 23,628 source inputs/modes, 41 separately validated caches and PM
facts, with live services and permissions conserved. Earlier busctl/controller/
observer failures remain failed; no source or callback is weakened.

Native private-policy schema/fixed-route checks and independent 0600 byte/source
review pass for one existing enrolled validation grant, with zero worker/model
requests. The anchored reader still refuses unsafe ancestry; the live policy
stays absent. This is not authenticated production workspace acceptance.

Hosted cea0cbf passes 576 portable +15 runtime-model cases and pinned/Windows
gates. Upstream remains red; Android verify passes while device jobs are pending.
No live activation, mode/grant/credential/model change, phone upgrade or new APK.
The complete executor/fence/rollback review and every original priority remain.
[Native evidence and exact limits](contracts/2026-11-14-native-systemd-and-policy.md).

The live dashboard read-only preflight verifies native owner/home/listener
identity, then gets HTTP 401 for the local owner token under its active auth gate.
No idle or retirement permit is requested. A supported provider sign-in is a
remaining executor prerequisite; local record/token possession is not a bypass.
Initial legacy-home/DNS preflight failures remain, with no HTTP sent by those
attempts. No live change occurs; the full goal stays active.

## 14 November 2026 - guarded retirement client and old-stop PM gate

The standalone retirement client adds 29 meaningful safety cases: no retry or
auth fallback, exact native owner/opaque permit/deadline checks, intent before
dispatch and uncertainty preservation on transport, journal or operator failure.
The complete Windows portable suite runs 605 cases: 602 pass, three existing
actual-POSIX skips. No new client test skips. The in-process SDK ASGI companion
is prepared/syntax-checked; native route execution and live provider/TCP acceptance
are not claimed. The full deployment executor/rollback is still being completed.

The current old loaded unit's stop/cleanup launcher also requires canonical-home
PM readiness; its explicit-interpreter start does not prove that readiness.
The renderer now records this additional gate, without changing any generated
wrapper/unit bytes. No PM/live service/policy/permission/credential/model/APK
change occurs. All original requirements and four priorities stay active.
[Exact scope and next native check](contracts/2026-11-14-retirement-client.md).

## 14 November 2026 - native retirement evidence accepted; fresh API26 failures retained

The actual Pi independently verifies 41 unit cases with no skips and six
unchanged-SDK ASGI outcomes across 12 exchanges. Native admission hold/cancel/
commit, no spent-permit replay, 28 credential-free journal rows, 742 loaded SDK
modules and 0 child exit verify. Whole 23,628-input/mode/41-cache, PM and live
reference/permission conservation pass. The initial argv-limit failure remains;
only its metadata handoff changes, with no unit replay or SDK/assertion change.
This is in-process loopback-token route acceptance, not live provider/TCP proof.
The live public provider list confirms username/password sign-in, without a
credential read, login or mutation. [Native scope](contracts/2026-11-14-retirement-client.md).

Fresh API26 cea0cbf shard 0 fails two navigation-node cases in phone-draft
cancellation and setup guide. Original ZIP digest and raw 540-start/538-positive/
two-failure result verify; adb exit 0 is not success. No retry/waiver is issued.
Sibling job statuses and run-source metadata do not complete raw/APK/cohort
acceptance. The original source1180 Demo cause stays open separately.
[Retained failures and next diagnostic action](contracts/2026-11-14-api26-cea-failures.md).

No live service, PM, policy, mode, credential, model or APK changes. All original
requirements and four priorities stay active. Next: capture before-cleanup
native lifecycle/window/Compose failure state and reproduce the demonstrated
API26 transitions; finish supported sign-in, pinned transport and complete
cutover/rollback preparation before separate live approval.

## 14 November 2026 - tested pre-cleanup navigation observations and one live reproduction

Code 827c6c0 adds safe non-atomic capture to the two API26 navigation failure
paths before cleanup. Independent reversal restores the exact failed-CI
interactions; no existing selector/assertion/pass-path wait, production or
original Demo-test change. Empty native window reads remain indeterminate.
Required build, 1,011 JVM cases/no skips and both lint variants/zero errors pass;
605 portable cases run with three existing POSIX skips. Whole source, original
debug signing, APK contents and native alignment verify. One controlled native
case proves capture precedes caller cleanup; earlier import/control/boot-check
failures remain. It does not prove an original cause or a production upgrade.

The existing navigation-shard1839 test is verified live: 541 planned cases retain
the original 540 in the same order plus the new control. Both failures remain
included and no new model gate is excluded. No terminal/full-cohort pass or
failure fix is claimed. Observe that exact operation before any retry. All
original scope stays active; live Pi/phone/models/credentials/APK release are
unchanged by this chunk. [Scope and evidence](contracts/2026-11-14-navigation-failure-observation.md).

## 14 November 2026 - native kernel socket proof and complete API26 cohort

Code cfe41ba adds a bounded read-only Linux observer of the exact reverse TCP
tuple/inode/FD plus process incarnation, UID and namespace. All 635 portable
cases run with three existing POSIX skips. The actual isolated Pi passes all 59
component unit methods with no skips and four guarded TCP exchanges over one
connection, using real kernel ownership and synthetic provider/protocol seams.
Independent raw/source/journal review verifies children ended and runtime inputs,
41 caches, PM facts, permissions and live references are unchanged. Deployed SDK
TCP/lifespan, supported provider sign-in and full transaction remain open.

Both existing API26 commands are terminal and independently verified: 541 plus
601 equals the exact disjoint 1,142-method standard inventory. The original Demo
and both recent failure cases pass; historical causes remain unproven. API37,
external phone/model, original-key upgrade and every other audit gate remain.
No running local/isolated check, live activation or new APK follows this result.
[Scope and evidence](contracts/2026-11-14-native-socket-owner-and-api26.md).

## 14 November 2026 - normal SDK provider flow observed, PM readiness held

Source 1da9973 passes 642 portable cases (639 pass/three existing POSIX skips)
and all 66 native component methods/no skips. The normal isolated serve CLI
completes real bundled-provider S256 login/code replay refusal/refresh, four
guarded retirement exchanges on the same kernel-verified socket, and observed
startup/finalization/owned SIGTERM. Independent source/raw/journal recovery
verifies 1,098 loaded SDK modules at both phases and unchanged runtime/live state.

Overall acceptance stays held by a real PM warning for ffmpeg/node/npm/pnpm/
ripgrep resolution. Zero final fence
refusals; earlier harness failures and native failure exits remain. Resolve the
staged supported PM/artifact/tool setup rather than copying facts or masking the
warning. No live user session, deployment, app input/phone/APK or grant change.
All original goal requirements remain active. [Scope and evidence](contracts/2026-11-14-sdk-provider-lifespan-pm-hold.md).

## 14 November 2026 - complete hosted API26/API37 standard matrix

The existing source3ccc788 run passes verify, all four device shards and coverage
aggregation. Independent raw-method recovery verifies 1,142 standard API26 cases
and 1,143 API37 cases, no failures/skips, exact disjoint unions and one shared
debug APK pair. All seven evidence ZIP sizes/hashes match GitHub metadata. The
twelve external-model methods, original failure causes, physical production
upgrade and full live interoperability remain separate and open. Upstream review
still fails: forty stable/152 inspected-main used-handler changes require review.
No rerun, cancellation, new APK, baseline reset or live activation follows.
[Exact source, hashes and limits](contracts/2026-11-14-hosted-standard-matrix.md).

## 14 November 2026 - staged PM repaired, fresh full SDK probe passes

Supported PM installs exactly five missing declared pinned tools; independent
seven-tool identity/tree/probe checks and normal doctor pass, with zero drift
and no startup warning. A fresh unchanged-source SDK fixture passes 66 native
component methods/no skips, eight real auth exchanges and four retirement
exchanges over one kernel-verified socket. Independent raw review confirms ten
credential-free journal rows, twelve lifespan events, normal owned SIGTERM,
1,098 loaded module identities at both phases and ended children. No final
warning/fence refusal; source, application facts, live references and modes
conserve. Earlier failed/held probes remain unchanged. Live-user/phone, canonical
PM, full transaction and every broader audit/release requirement stay open.
Next: bounded exclusive cutover executor/journal/recovery and rollback, with a
concrete separate live approval only after its final packet is ready.
[Exact scope, pins and evidence](contracts/2026-11-14-staged-pm-readiness-and-sdk-pass.md).

## 14 November 2026 - tested exclusive durable journal component

The source-only journal binds a previously observed private directory identity,
uses actual POSIX flock/no-follow inode checks and fsynced closed-schema records,
and preserves interrupted/unknown work without resume or replay authority.
Independent native recovery verifies all 39 methods/no skips and exact sources;
the full Windows suite runs 681 cases: 654 pass, 27 POSIX skips (24 new journal
methods run on Pi, three existing skips). Earlier import/cwd failures and the
37-method snapshot remain. SDK inputs/caches/facts, parent modes and live state
conserve. The complete coordinator, native effects/reconciliation/rollback,
canonical PM and every original audit/phone/release requirement remain open.
[Component scope and evidence](contracts/2026-11-14-exclusive-cutover-journal.md).

## 14 November 2026 - fixed coordinator and explicit separate recovery

The native exclusive journal now carries durable execution-approval bindings
and new recovery operations tied to exact prior bytes, without resuming forward
steps. The coordinator enforces nineteen forward/thirteen recovery stages,
fresh native observation contracts, post-intent work/deadline/journal checks
and verified effects. Failures hold without retry or automatic compensation.
All 95 focused methods pass on Pi/no skips, with actual journal/files/locks and
explicit synthetic SDK/manager seams. The full Windows suite runs 737 cases:
676 pass/61 POSIX skips; 58 coordinator/journal platform cases run on Pi and
three pre-existing skips retain scope. Independent raw/source/termination review
passes, with runtime/facts/modes/live state conserved. Concrete production native
adapters, their end-to-end gates and separate live approval remain before cutover;
every original audit/phone/release requirement stays active. No APK change.
[Source, exact scope and evidence](contracts/2026-11-14-fixed-cutover-coordinator.md).

## 14 November 2026 - concrete native service-manager component

The pinned Linux user-D-Bus adapter now verifies exact journal authorization,
loaded command/process preimages, JobRemoved completion and actual native
start/stop/cgroup/helper outcomes. All 23 boundary methods pass on Pi/no skips;
the owned lifecycle completes six distinct jobs, refuses six spent actions and
ends eight main/child incarnations with eight successful helpers. Independent
read-only source/raw/journal/process/package review passes. Live references,
modes, app/tool facts and SDK content conserve. Non-service fixture prerequisites
are explicitly synthetic; PM/backups/admission/publication/reload/live-user and
native fault/recovery acceptance remain. Windows: 760 cases, 697 pass/63 platform
skips. All original goal tasks remain active; no live activation or APK change.
[Source, exact scope, retained failures and evidence](contracts/2026-11-14-native-service-manager.md).

## 14 November 2026 - native dispatch replay refusal and hosted matrix

Failure-path review finds and fixes the initial adapter's journal-owner gap.
Native dispatch now claims an exact authorized pending intent once on its
original live journal/PID; adapter replacement, reopening and fork cannot replay
it. All 122 related methods pass on Pi/no skips, including four new actual POSIX
regressions. The fresh owned six-job lifecycle and independent source/raw/native
cleanup/package review pass, preserving the earlier controller-metadata failure.
Windows: 764 cases, 697 pass/67 platform skips. Source654d839 hosted Android raw
and actual APK/JVM/lint recovery verifies 1,142 API26 / 1,143 API37 methods, 1,011
JVM cases and zero-error lint (52/51 warnings). Original failure causes, all
external-model/phone/production and full native/live audit gates remain open.
No live activation or published APK change; the full goal stays active.
[Exact source, retained failure and evidence](contracts/2026-11-14-one-use-native-dispatch.md).

## 14 November 2026 - actual native errors, late completion and replay refusal

Immutable native attempt evidence now distinguishes claimed/accepted/job_done/
verified and survives actor close without becoming replay authority. All 124
related Pi methods pass/no skips. Five actual owned scenarios verify replacement/
reopen refusal, stop/post-helper errors and completion after the caller deadline;
each original intent stays pending. The normal lifecycle plus error scenarios
verify nine unique jobs, eighteen ended main/child incarnations and eighteen
helper executions, including two injected nonzero exits. Independent raw/source/
job/journal/native/package review passes with live state conserved. Preserve the
first observer-transition failure and terminal readback; production guards are
unchanged. Windows: 766 cases, 699 pass/67 platform skips. Other native adapters,
remaining error/recovery and the entire original audit/phone/release goal stay
open. No live activation or APK change.
[Exact acceptance, retained failure and evidence](contracts/2026-11-14-native-service-error-paths.md).

## 14 November 2026 - native file publication and named modes

The new exact file/mode component enforces complete closed-role catalogs,
native directory/file preimages, one-use journal claims, private durable effect
receipts and actual postimages. Atomic no-replace/exchange preserves concurrent
and displaced entries; seven named 0775-to-0755 descriptor changes are nonrecursive.
Separate recovery retains retired entries and restores old link/regular CLI
forms without data/history/model effects. All 37 methods pass on Pi/no skips,
including 29 Linux methods; independent source/raw/process/scratch/runtime/live
review passes. Windows: 803 cases, 707 pass/96 skips. Non-file prerequisites are
synthetic and temporary unit files are cleaned; exact renderer/live catalogs,
missing-parent creation and composed retained packet acceptance remain. No live
path, permission, policy, service or APK changes; the entire original goal stays.
[Exact scope, native cases and evidence](contracts/2026-11-14-native-file-publication.md).

## 14 November 2026 - exact renderer catalog and retained publication/recovery

The renderer binds ten exact paths/payloads to native preimages, reviewed hashes
and the existing policy parser. Explicit one-level parent creation is part of
the original stage claim; witnessed new inodes and resolved catalogs enter the
durable receipts before file effects. The retained owned fixture verifies eight
actual forward/recovery file/mode stages, five publication parents, five retained
entries, original CLI restoration and newer-data preservation. Independent raw/
native/source/history/policy review passes with live state conserved. All 62 Pi
methods pass/no skips; Windows: 828 cases, 716 pass/112 platform skips. Preserve
the combined fault-hook failure and corrected object-bound injection, without
changing assertions. Non-file fixture stages remain explicit synthetic; full
protected ancestry, actual live paths and complete PM/backup/admission/reload/
health/recovery acceptance remain. No live activation or APK change; full goal stays.
[Exact scope, retained files/failures and evidence](contracts/2026-11-14-rendered-publication-recovery.md).

## Actual publication catalog checkpoint - 14 November 2026

The actual reviewed Pi generation now passes native read-only catalog capture
and independent reconciliation: ten exact paths/preimages, matching staged
wrappers, the existing literal CLI symlink and three missing publication parents.
All seven reviewed 0775 directory identities remain unchanged. A separate
23-entry ancestry inventory has no additional projected blocker beyond those
seven proposed mode changes; it is not a protected-reader or descriptor-guard
acceptance. Source/facts/live service incarnations are conserved; zero live
writes, service actions, worker requests or inference calls. Full protected
ancestry, canonical PM/backups/admission/reload/authenticated health and complete
runtime-only recovery remain. The full goal and every original requirement stay
active; no APK change.
[Exact scope](contracts/2026-11-14-actual-publication-catalog.md).

## Guarded publication ancestry checkpoint - 14 November 2026

The renderer now captures descriptor-anchored publication ancestry and the
selected source-root identity. The publisher binds its reviewed ancestry hash,
checks it throughout each claimed stage, records state transitions and accepts
only the seven actual named mode effects and witnessed new parents. The guarded
owned fixture completes eight forward/recovery stages, preserving five retired
entries, the original CLI and newer data. All 80 Pi methods pass/no skips;
Windows: 846 cases, 719 pass/127 platform skips. Independent raw/native/source/
history/policy review passes. Real preflight captures 20 existing directories
and three missing parents; publication correctly refuses before the seven
unchanged 0775 modes are secured. Full PM/backup/admission/reload/authenticated
health/history/graph and complete runtime-only cutover/recovery remain open.
Journal/PM/input ancestry needs its own backend binding; this publication guard
does not attest every operational path. No live change or APK change. Every
original audit/on-device/security/release requirement remains active.
[Exact source and scope](contracts/2026-11-14-publication-ancestry.md).

## Exact PM home selection checkpoint - 14 November 2026

A fresh no-site, source-bound observer now distinguishes exact PM home/store/
owner and committed selection from fallback interpreter paths. It executes only
six verified SDK module snapshots, binds the install stamp and expected facts,
detects native input/facts drift and refuses effects or unknown SDK imports.
All 14 Pi methods pass/no skips. Independent recovery verifies four actual
contexts: both canonical-home selections are missing; both owning homes have
committed selections. This confirms both canonical preparation prerequisites;
it is not PM currency, normal launcher or full readiness acceptance. Windows:
860 cases, 723 pass/137 platform skips. The native wrapper's final comparison
failed through private-variable shadowing after all five phases ended zero;
original failure stays failed, with component evidence recovered read-only.
No probe replay, PM action, live write or service change. Every original audit/
phone/security/release requirement remains active.
[Actual contexts and evidence](contracts/2026-11-14-pm-home-selection.md).

## Native PM preparation checkpoint - 14 November 2026

A journal-bound PM preparation actor now dispatches one supported full install
inside an exact finite native maintenance unit. It binds reviewed source/home/
store, the manager/controller incarnation and protected inputs, retains bounded
logs and receipts, then independently verifies currency, committed facts and all
four activation stamps. Actor/replacement reuse cannot replay a claimed step.
All **48 Pi cohort methods pass/no skips**, followed by one actual candidate
install in a fresh private home and an ARM64 dependency probe. Independent raw/
native/source review passes; both owned units are stopped with empty cgroups.
Windows: **883 cases, 733 pass/150 platform skips**. Thirteen new Linux methods
run in this cohort; the 25 service cases overlap earlier evidence.

The first actual sync committed dependencies and passed SDK currency, but left
activation stamps missing. Its outer attempt remains failed/held, reconciled
read-only without replay or manufactured stamps. The corrected command uses
Hermes' supported full-install path in a different fresh acceptance home. Two
earlier pre-dispatch fixture failures remain recorded. The source inventory,
41 SDK caches, existing facts, seven modes and live service incarnations conserve.
Both canonical-home selections remain unprepared. Full operational ancestry,
fresh encrypted backups, admission/retirement/reload, authenticated health/
history/graph and complete runtime-only forward/recovery acceptance remain before
the concrete final packet and separate live approval. Every original audit,
phone/local-model/security/release requirement stays active. APK/build inputs
are unchanged.
[Source, failures and exact scope](contracts/2026-11-14-native-pm-preparation.md).

## Shared operational ancestry checkpoint - 14 November 2026

The journal and production PM actor now bind one reviewed descriptor ancestry
with the publisher. Ten explicit roles cover journal, canonical-home context,
old/new sources and stores, backup output/program/identity parents and executor.
Every journal check revalidates that boundary. Production PM refuses a missing
boundary, an unguarded/different journal or a different role/path; hashes alone
do not substitute for native witnesses. The publisher advances a witness only
after observing its actual mode/parent effect, before writing a guarded receipt.

All **208 affected Pi methods pass/no skips**, including 21 operational boundary
cases and the existing journal/publication/PM/service cohorts. A separate actual
SDK install shares the real-root guard with its journal in a fresh isolated home;
currency, four activation inputs, ARM64 imports and retained data verify.
Independent raw/source/native review passes. A read-only actual-path observation
also verifies ten existing operational roots. Windows: **905 cases, 737 pass/168
platform skips**; 165 platform methods have scoped Pi evidence, three older cases
retain scope. Both owned units stopped with empty cgroups; source, 41 SDK caches,
existing facts, seven real modes and live service incarnations are unchanged.

Parent ancestry does not verify backup contents, a decrypt/restore, program/key
file inputs, admission, reload or authenticated health. Both canonical-home PM
selections remain unprepared. Next implement the fresh encrypted-backup adapter,
then finish the full bounded transaction/recovery and concrete final packet
before separate live approval. All original API26, upstream, project/worker/NAS,
automation/integration, phone/local-AI/security and signed-release tasks remain
active. Android/build inputs and the published beta.9 APK are unchanged.
[Source and acceptance scope](contracts/2026-11-14-operational-ancestry.md).

## Backup archive checkpoint - 14 November 2026

The backup content component now verifies the exact pinned SDK-selected member
set, streamed CRC/hash/size bounds and SQLite integrity in fresh private images.
It rejects duplicates, extras/missing files, unsafe ZIP types, corrupt content,
empty/truncated SQLite images and attempts to classify a `.db` as a byte copy.
A reproduced pre-publication counterexample confirms SQLite accepted zero bytes
as an empty database; strict header/page checks now refuse it.

All **22 Pi methods pass/no skips**. A separate actual SDK/age fixture verifies
11 selected state members, seven exclusions, two committed uncheckpointed WAL
rows, matching encrypted/decrypted ZIP hashes and retained source data. Only
generated fixture data and a disposable private key are used. Successful fixture
plaintext is removed by exact native identity. Independent raw/source/ZIP/SQL/
crypto readback passes; both owned units stopped. Windows: **927 cases, 757 pass/
170 platform skips**; 167 platform methods have scoped Pi evidence and three
older cases retain scope. All 23,628 source inputs, 41 SDK caches, existing facts,
seven real modes and live service incarnations conserve.

This is content verification plus a native fixture, not the production backup
transaction, private Release publication, fleet freeze or operational restore.
Next implement the journal-bound one-use backup transaction and private upload/
download verification around this path, then finish admission/reload/health and
the full bounded runtime recovery packet before separate live approval. Every
original audit, local-AI/phone/security and signed-release requirement stays
active. Android/build inputs and the beta.9 APK are unchanged.
[Exact source and scope](contracts/2026-11-14-backup-archive-verification.md).

## 14 November 2026 - private publication component and Windows identity fix

The one-use private Release publisher binds the already claimed backup stage,
native journal/manager and operational paths. It refuses collisions and oversize
assets, sends each asset once, verifies downloaded bytes and holds uncertain
effects without overwrite or replay. The final combined Pi cohort passes **58
methods/no skips**: 32 publication cases and 26 archive cases. Publication uses
loopback protocol fixtures; the earlier SDK/age ciphertext is unchanged after
transfer. Real GitHub authentication/TLS/publication remains unaccepted.

A reproduced Windows path/handle `ctime` disagreement now uses explicit birth
time on Windows while preserving native/content fields and POSIX change time.
Four regressions and 250 fresh native images pass. Final Windows: **963 cases,
774 pass/189 platform skips**; 186 platform cases have scoped Pi evidence, three
older cases retain scope. Independent raw/native/source readback passes; all
owned units are stopped. Existing source/facts/modes/live services conserve.
Earlier failures remain recorded.

Next compose the complete one-use snapshot/encryption/verification/publication
backup stage; this component cannot supply `fresh_backup_verified`. Admission,
reload, authenticated health and full runtime recovery remain before the final
live packet/approval. Every original audit, phone/local-AI/security and signed
release requirement stays active. Android inputs and beta.9 are unchanged.
[Current evidence](contracts/2026-11-14-private-backup-publication.md).

## 15 November 2026 - complete isolated backup stage verified

The journal-bound one-use stage now composes actual SDK snapshot/selection,
archive/SQLite checks, age encryption/decryption and once-only private publication.
All **97 Pi methods pass/no skips**, followed by one actual generated-state SDK/
age stage with loopback publication. Independent exact-specification/receipt/
crypto/SQL readback verifies 12 members, two committed WAL rows, both downloaded
assets, preserved source and removal of verified plaintext. All four owned units
are stopped/unloaded; earlier preflight/native failures remain recorded.

Windows: **1,002 cases, 788 pass/214 platform skips**; 211 platform cases have scoped
Pi evidence, three older cases retain scope. Code inputs now bind actual PM hard
links and 0600/0711 modes without changing them; keys/programs/artifacts remain
single-link inputs. All 23,628 SDK inputs, 41 caches, 5,033 dependency code files,
existing facts/modes/live services conserve. The trial uses 256 pinned loaded
source modules and a disposable fixture key, with no real GitHub or live home.

Current completeness requires file-backed configuration and built-in memory;
external providers/paths and linked profiles hold for review rather than disappear.
Real private GitHub/live-home backup, external-provider support and operational
restore remain unaccepted. Next implement journal-bound admission/retirement and
full executor observations, then reload/authenticated health/runtime recovery
before the final live packet/approval. Every original audit, local-AI/phone/
security/signed-release requirement remains active. Android/beta.9 are unchanged.
[Current backup evidence](contracts/2026-11-15-backup-transaction.md).

## Hosted CI acceptance follow-up - 15 November 2026

Hosted follow-up: source09a0c8a's [parser job](https://github.com/DionCroft/Signal_Grove/actions/runs/43656148154)
fails with 14 failures/36 errors because ordinary Ubuntu discovery lacks the
required native maintenance unit/fixture context. [Android CI](https://github.com/DionCroft/Signal_Grove/actions/runs/43656148181)
therefore stops before Android validation; its device-summary job has no shard
artifacts. The worker workflow passes. Those original logs remain unchanged.
Local/Pi acceptance above does not close hosted CI. Repair and verify the native
fixture setup before resuming downstream admission/release work; preserve the
assertions and explicit native coverage rather than hiding these failures.

This is a newly verified incomplete acceptance gate in the same full objective.
No original task or required check is removed.

## Native CI setup implementation - 15 November 2026

The native CI fixture repair is implemented: a finite user-manager unit,
pinned Jeepney, generated age fixture and exact positive-method accounting.
Windows: **1,008 cases, 794 pass/214 platform skips**. The final controlled Pi
cohort passes **64 methods/no skips**, independently raw/source/crypto/manager
verified. The first failed import-root run remains; both units are stopped and
live state is unchanged. Actual hosted setup/full Linux/Android acceptance is
pending the new source's jobs. [Evidence and scope](contracts/2026-11-15-native-policy-ci.md).

Verify the exact hosted source/jobs before continuing downstream acceptance.
All original requirements remain in the same active objective.

## Exact auth/PM dependency review - 15 November 2026

Exact stable auth/PM review now admits three entries with 18-source fences:
stable findings **40 → 37**; inspected main f578714 retains **169**. All original
baseline data and earlier reviews remain exact. A fresh unchanged auth/loader
probe passes 87 cases/949 loaded-module hashes; all 54 dependency counterexamples
refuse drift. Windows: **1,015 cases, 801 pass/214 platform skips**. Earlier
historical-vector failures remain, with original golden hashes preserved.

The source7e1bd25 hosted policy setup passes all 1,008 Linux methods/no skips.
Its Android build passes 1,011 JVM cases and both lint variants; actual artifact,
raw XML and APK hashes independently verify. Four device shards remain live.
New PM policy cases and the full device union need exact new results. Live
services, owner data and published beta.9 are unchanged.
[Exact source, tests and remaining scope](contracts/2026-11-15-auth-pm-source-fence.md).

Every unresolved original requirement remains. Continue current job observation,
remaining used/transitive/shutdown review and journal-bound native admission/
executor integration before the separate complete live/release gates.

## Native retirement and hosted acceptance checkpoint - 15 November 2026

Journal-bound standalone-serve retirement now passes **81 Pi methods/no skips**,
including 17 new native cases; Windows: **1,037 cases, 806 pass/231 platform skips**.
Independent raw/source/receipt/native identity review confirms all 19 inspected
temporary units are stopped and live state is conserved. The server fixture is
synthetic; actual SDK actor integration, gateway drain and the unified native
executor/reload/health/runtime recovery remain required.

Parent source8d01e9 passes all **1,015 hosted Linux policy methods/no skips**.
Source7e1bd25's complete standard Android gate now passes **1,142 API26 / 1,143
API37 methods** with independently verified raw disjoint unions, matching actual
APK hashes, 1,011 JVM cases and both lint variants. All three retained historical
methods pass on both APIs; their original causes remain unproven. Twelve external
model methods and final phone/production-release gates remain. Newer source8d's
build reports success; its four device shards and artifact acceptance are pending.
Stable/main compatibility still has **37 / 169 used-handler findings** requiring
review. The full original goal, owner data, live services and beta.9 remain.
[Exact implementation, evidence and next stage](contracts/2026-11-15-native-serve-retirement.md).

The next action is to **exercise the journal-bound retirement actor against the
actual normal SDK in an owned native role**, then complete gateway drain and the
unified executor/reload/health/runtime recovery while reviewing the remaining
37 stable / 169 inspected-main findings. Observe existing hosted jobs; retain all
original audit and final phone/release gates.

This checkpoint changes no objective or acceptance requirement. The same full
goal stays active; component success does not authorize live deployment.

## Hosted retirement proof and main drift - 15 November 2026

Source876's full hosted policy gate now passes **1,037 Linux methods/no skips**,
independently verified against raw logs, the exact driver and Windows inventory.
All 17 native retirement and five portable retirement cases pass. Source8d's
1,011-case JVM/lint/actual-APK artifact is independently verified; its four
device shards remain live. Source7e's completed 1,142 / 1,143 API26/API37 gate
retains its source-specific scope. Final phone and production acceptance remain.

Upstream main moved from f578714 (**169 findings**) to b2c6bc4 (**171**): the new
entries are WebSocket dispatch and implicit profile binding. Stable remains
**37**. The required review gate stays failed; no baseline/finding is waived.
The same full goal remains active, with no live changes or new APK release.
[Raw/source proof and remaining scope](contracts/2026-11-15-retirement-hosted-followup.md).

Retain the two newly observed main findings in the same full goal. Next run the
actual SDK/native-role actor trial, then complete gateway drain and the unified
executor; every original requirement and uncertain outcome remains.

## Full inventory and actual SDK timing checkpoint - 15 November 2026

Full-inventory receipt handling is fixed: **83 Pi methods/no skips**, including
19 retirement cases; Windows **1,039 cases, 806 pass/233 platform skips**. The
original 160,736-byte identity-map failure is preserved; the 1,006-file case now
uses a 3,682-byte receipt while verifying every content/native identity. An
identical-byte rewrite after commit still holds unknown without replay.

The actual SDK/native-role trial reaches generated-provider PKCE login/refresh
but refuses the pinned socket before dispatch. Full 23,628-file verification
measures **14.663 s**, while the unchanged SDK HTTP keep-alive is **5 s**. This
supports the ordering diagnosis; original-call timing was not instrumented.
Keep the real SDK actor/executor gate open. All 44 inspected temporary units
are stopped; four original failures remain. Live state, owner data and beta.9
are unchanged. [Exact source, failures and next stage](contracts/2026-11-15-sdk-retirement-inventory-and-timing.md).

The next action is to **fix source-verification/connection ordering without
weakening full source or native-owner checks**, then prove the actual SDK actor
and complete gateway drain and the unified executor/reload/health/runtime recovery.
Continue the remaining 37 stable / 171 inspected-main findings, existing CI jobs
and every original audit, phone and release gate.

This concrete runtime defect remains in the same full objective. No original
requirement, historical failure, security boundary or release gate is removed.

## Actual SDK prepared-source retirement checkpoint - 15 November 2026

Source preparation before login now passes the actual normal SDK/native-role
retirement trial with **all 23,628 SDK / 32 executor files** bound. Fresh native
file/directory checks remain before dispatch and after commit. The same socket
carries login/refresh and the four retirement requests; one SDK commit, a
3,894-byte receipt, 1,098 loaded-module origins and 12 lifecycle events verify.
The journal remains pending; full executor/production acceptance stays open.

Final native cohort: **91 methods/no skips**, including 27 retirement cases.
Windows: **1,047 cases, 806 pass/241 platform skips**. All 104 reconciled temporary
units are stopped; five original failures remain. Parent sourceb3's hosted
1,039-method suite and source8d's full **1,142 API26 / 1,143 API37** gate are
independently verified. The new source's hosted checks, original UI failure causes,
external-model/phone/production gates and all other original audit requirements
remain. Live state and beta.9 are unchanged. [Exact source, proof and scope](contracts/2026-11-15-prelogin-source-witness.md).

The next action is to **implement native gateway drain and compose the unified
executor**, then prove reload/authenticated health and bounded runtime-only recovery
before the separate complete live approval packet. Continue the remaining
37 stable / 171 inspected-main findings and every original audit, phone and
release gate; observe existing hosted jobs without replaying unknown work.

No original requirement or prior unknown/failure is removed. The same full goal
remains active; no live deployment or production release follows this component.

## Native gateway observer checkpoint and backup hold - 15 November 2026

The new read-only gateway observer has **26 focused cases: 18 portable and
eight actual Linux peer/framing cases**. The final Windows suite passes **824 of
1,073 cases, with 249 platform skips**. Four fresh maintained-SDK peers verify
eight real Unix requests, the native PID/start/boot/UID binding and idle/busy/
unknown/unenrolled projections. The runner and ledger are generated fixtures;
normal GatewayRunner startup, real admission freeze, drain and fleet switching
are not accepted by this component.

The final broad native rerun is **held: 99 methods, 58 pass, one failure and 40
errors, no skips**. All eight gateway cases pass. The first existing backup case
encrypts successfully, then holds before proving its decryption child; no upload
occurs. Later cases refuse the extra maintenance-unit process. The original
receipt and failed unit are preserved; the cause is unproven. The earlier
99-method positive cohort has its own source scope and does not erase this run.

Previous source `09306e6` independently passes **1,047 hosted Linux policy
methods/no skips**. Source8d retains its full **1,142 API26 / 1,143 API37** gate.
The current source's hosted/full-native acceptance, original UI failure causes,
37 stable / 171 inspected-main findings, real project/worker/integration and
physical-phone/original-key release gates remain. Live services and beta.9 are
unchanged. [Exact implementation, failed checks and evidence](contracts/2026-11-15-native-gateway-observation.md).

The next action is to **instrument and diagnose the native backup decryption
child hold**, preserving its artifacts and strict single-process admission.
Then complete journal-bound gateway drain, normal GatewayRunner qualification,
all-profile/worker work coverage and the unified executor, reload/authenticated
health and bounded runtime-only recovery. Both canonical PM contexts and the
seven real modes remain unactivated. Prepare the full separate live approval
packet only after these gates; retain every original audit and release task.

No original requirement is removed; the full goal remains active.

## Strict backup-child observation checkpoint - 15 November 2026

Strict backup-child diagnostics now retain the exact Popen handle and a
credential-free per-check hold receipt. A wrong-executable regression verifies
that no input or backup/publication effect is permitted. The fresh complete
controlled cohort passes **100 native methods/no skips**; Windows passes **824
of 1,074 cases, with 250 platform skips**. The prior 99-method failed run remains.

A separate generated-data diagnostic reproduces **three holds in 100 fresh
decryptor starts**: incarnation, UID and cgroup pass, while executable path and
inode do not match the reviewed program. All three receive **zero ciphertext
bytes** and every child ends. The other 97 generated round trips verify. This
narrows the failure to executable observation; the exact cause and safe fix are
still unproven. No check is relaxed and no held backup is replayed.

Previous source `97db9f3` independently passes **1,073 hosted Linux policy
methods/no skips**, including all 26 gateway cases. Current-source hosted checks
remain separate. Source8d retains **1,142 API26 / 1,143 API37** standard methods;
all original UI, upstream (37 stable / 171 inspected-main findings), real project/
worker/integration, local-AI/physical-phone and original-key release gates remain.
Live services and beta.9 are unchanged. [Exact source, reproduction and scope](contracts/2026-11-15-backup-child-observation.md).

The next action is to **identify the executable transition in the same original
spawned backup child**, then implement and validate a bounded native handoff
without accepting an arbitrary image, widening trust or replaying the held
operation. Preserve its artifacts and failed unit. Continue journal-bound gateway
drain, normal GatewayRunner/all-profile/worker coverage, the unified executor,
reload/authenticated health and runtime-only recovery afterward. Both canonical
PM contexts, the seven real modes and the separate final live approval remain.
Every original audit, phone, integration and production-release requirement stays.

No original requirement or historical failed/unknown outcome is removed.

## Original-child exec handoff checkpoint - 15 November 2026

The backup actor now observes the **same original child** through the known
executor-to-reviewed-program transition. It requires matching incarnation,
parent, UID, executable path/inode and cgroup before input, within the approval
deadline and a 500ms/64-sample acceptance bound. Receipt-write expiry also holds.
The original spawn is retained throughout; wrong images, exited children,
changed owners and missing evidence remain unknown without redispatch.

Final checks: **104 native methods/no skips** and **824 Windows passes in 1,078
cases, with 254 platform skips**. All **600 fresh decryptor starts** complete;
five require a second native observation of the unchanged incarnation. Five
focused receipt scenarios verify successful handoff, timeout, wrong image, exit
and receipt-write expiry. The clock/procfs stay real; one negative test injects
receipt latency. A fresh actual SDK/age/loopback stage independently verifies
**12 archive members, two committed WAL rows, 256 SDK module origins and 5,033
dependency files**, exact bytes, retained source and removed verified plaintext.

The Pi's kernel ordering and these native handoffs support the startup-window
diagnosis. The original failure lacked image details, so its exact historical
cause remains unproven; its failed unit/receipts and two reader failures stay.
All inspected fixture owners/units have ended. Previous source `51fb573` passes
**1,074 hosted Linux methods/no skips**; current-source hosted checks remain
separate. Source8d retains its independently verified **1,142 API26 / 1,143 API37**
gate. Source09306's standard Android jobs now report success; raw/APK review is
pending. All original upstream, project/worker/integration, phone and release
requirements remain. Live services and beta.9 are unchanged.
[Exact source, evidence and limits](contracts/2026-11-15-original-child-exec-handoff.md).

The next action is to **implement journal-bound native gateway drain and qualify
normal GatewayRunner**, then compose the unified executor with all-profile/
worker admission, reload/authenticated health and bounded runtime-only recovery.
Reconcile source09306's completed Android artifacts and continue the recorded
37 stable / 171 inspected-main findings and original UI failure investigations.
Both canonical PM contexts, seven real modes, policy/launcher references, real
private GitHub/live-home backup and final live approval remain unactivated.
Every original project, integration, local-AI, phone and signed-release gate stays.

No original requirement or failed/unknown receipt is removed; the full goal stays active.
