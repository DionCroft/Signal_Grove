# Compatibility and protocol scope

## Beta.21 on Android 8 and later

Both signed emulator upgrades from beta.20 passed. This release does not extend the supported server range. The [upstream inspection](https://github.com/DionCroft/Signal_Grove/actions/runs/52870882266) found changes requiring human review. Signal Grove now supports both schema paths for scheduling. Newer Hermes versions retired MCP catalogue installation. Do not rely on the former installer. Check the capabilities of your own host. [Preview notes](releases/1.1.0-beta.21.md)

## Signal Grove beta.16 preview

Android 8 and later can install the signed preview. The matching production
signer supports an in-place upgrade from beta.15. [Release and checks](releases/1.1.0-beta.16.md).

## Signal Grove beta.15 preview

The signed preview includes three dark palettes on Android 8 and later.
Theme selection and system-bar icon appearance were tested on Android 8
and 17 emulators. Changing palettes works without a network connection.
[Release and checks](releases/1.1.0-beta.15.md).

## Signal Grove beta.14 preview

Android 8 and later can install the public APK. Continue in Hermes
uses a dashboard sign-in, a verified profile and the shared gateway
session. This exposes follow-up text, live activity and approval
decisions for attached chats where the gateway grants access. Earlier
history remains available via the existing API. The tested prompt and
approval flow used emulator fixtures. Live Pi interoperability remains
in the audit.
[Release and checks](releases/1.1.0-beta.14.md).

## Signal Grove beta.10 preview

The signed APK starts on Android 8 and 17. On-device inference requires
a supported 64-bit process and sufficient storage and RAM. A physical
Android 17 phone generated with a verified LFM3 GGUF offline.
The live Hermes check used the owner's saved API and dashboard sessions
to load existing conversation and project metadata. The independently
verified device suite covered 1,241 Android 8 and 1,242 Android 17 methods.
Wider Hermes version and worker/automation acceptance remain in the
audit. [Release and checks](releases/1.1.0-beta.10.md).

## 13 November 2026 - heartbeat candidate verified; second API26 failure retained

An exact-pin experimental two-file SDK patch closes heartbeat admission and
drains its single cleanup before database closure. The canonical source tools
verify all 23,586 files and pass eight real-helper/SQLite regressions. Separate
private native owner trials pass empty, seeded and actual held-SQLite scopes;
the close fence returns in 1.224 s with both profile DBs open, then closes them
after drain. Those trials exit 0 without late reopen. Unmodified upstream still
retains its warning/exit 2; public native candidate-mode integration is pending.

The full local suites pass 438 policy + 15 runtime-model cases and the required
Android build passes 1,011 JVM/97 reports and zero-error lint (51/50 warnings).
Android source, production APKs and live services are unchanged. The preceding
b5433027 API26 shard 0 now retains a separate scroll-preservation failure:
`RuntimeSelectionTest` cannot find `chat-messages`. Its raw artifact/log hashes
verify; no common cause with the original Demo failure or full gate is claimed.
All original audit and production/live/worker requirements remain active.

[Exact candidate provenance, tests and limits](contracts/2026-11-13-heartbeat-lifecycle-candidate.md).

## 13 November 2026 - original Demo shard passes; shutdown cause traced

The original source1180 API26 shard1/2 passes all 598 cases locally after15
unchanged class-trial passes. The hosted failure remains unreproduced/unfixed.
Failure-only sanitized fixture snapshots preserve its assertions and timing.
A fresh original-key diagnostic pair passes 5 focused native cases; full
clean-head Android coverage remains pending.

Both default and optional-trace owner probes preserve the actual shutdown
warning/exit 2. The trace confirms a heartbeat callback writes after shared DB
closure. Seeded mode retains 20 real-owner room checks; no SDK/deployed fix is
claimed. Fresh stable/main scans flag 40/104 changed used handlers; the 3 newly
flagged model/profile handlers are statically triaged without waivers.

Required build checks pass1011 JVM/97 reports,422 policy and15 runtime-model
cases; lint has0 errors (51/50 warnings). Product behavior and public beta.9
are unchanged. Final production-phone, real worker/project/automation/integration
and all original acceptance obligations remain. See [exact evidence](contracts/2026-11-13-demo-shutdown-diagnostics.md).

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

## 13 November 2026 - current source inspection and phone-output scope

Exact-source0ee08e3 parser/registry/sidecar and worker CI jobs pass. Four artifact
ZIP hashes verify. Stable3b42157 retains40 changed-used-handler review findings;
inspected main415fa335b4d98ecf00e29e88625bb478dc63fb67 retains101. No used routes
are removed. These remain semantic/transitive review work; no waiver or baseline
reset is added. The prior main1773 pin remains historical evidence.

Fresh original-key code114 passes five actual offline cases, including clean
garden output and LFM3/Qwen model switching. Two completion-fixture cases hit
their short total-token limits; measured test-only corrections await acceptance.
Complete standard-device union, final production upgrade/live integration and
all original compatibility/audit requirements stay open.
[Current exact scope](contracts/2026-11-13-natural-output-phone.md).


## 12 November 2026 - fresh upstream main pin advances

The independently hash-verified b182 compatibility artifacts inspect stable
`3b421578588243f920886e6fe79a6faa87ea026e` with40 changed used handlers and
main `1773ba3bab962dc7755a64ddfb1235428d32b1ec` with101. The preceding inspected
main2bfa6b0 had100. The newly flagged key is `env_config:_normalize_root_model_keys`;
other transitive/semantic review remains required. Neither report removes a used
route; both require review. These are review findings, not proven bug counts.
No baseline, handler waiver, app/APK or live service changes. The failed verifier
expecting the older main count is retained; the same downloaded ZIPs and exact
reports are independently reconciled without another download.
[Current signed-candidate and release scope](contracts/2026-11-12-reviewed-main-beta9-candidate.md).

## 12 November 2026 - native owner room reads and complete Android code freeze

Exact stable 3b42157 now has 20 seeded native-owner room checks using the actual
Windows current-user DACL/SID, native control tickets and canonical sockets.
Synthetic room rows and management-only rename events exercise owner/legacy-login
visibility, foreign/private and sibling-profile refusal, bounded visible paging,
same IDs in separate profiles and monotonic event history. Six rooms/18 events
and ownership rows per profile are unchanged after reads and actual process exit.
Successful response corpora contain no foreign canaries; no model/tool turn or
admission occurs. 1,207 loaded source modules independently match Git hashes.

The original empty mode also passes its protocol/store checks with 1,206 imported
modules. Both actual supervisor invocations return 2 with the retained one-warning
DB-reopen shutdown finding. Clean/full lifecycle is not accepted. Four preflight
refusals and 422 portable/15 runtime/checksum policies pass. The short dependency
alias preserves its identical resolved read-only site; no dependency install,
SDK patch, actor/auth bypass or warning suppression occurs.

The 2970ffb complete Android gate independently verifies 1,135 API26/1,136 API37
unique cases from all four raw partitions and exactly reproduces its hosted
summary. This includes the three new workspace/outline cases. External-model
acceptance stays separate. Later Python/docs chunks retain 543 identical Android/
native/build inputs; their source and existing APK identities are not relabelled.
Phone/Pi/Spark and all original audit requirements remain. Beta.9 is unpublished.

[Exact source, adapters, failures and remaining release gates](contracts/2026-11-12-native-owner-room-reads.md).

## 12 November 2026 - exact current-stable canonical authority

The existing authority probe adds immutable stable 3b42157 with 57 critical Git-blob
guards. Earlier variants, fixture bodies and assertions remain. Exact final
repository source passes 46 authority/wire cases and 13 attach-first cases in
separate fresh isolated fixtures, hashing 532/520 loaded modules with zero
unexpected denial. The real dispatcher, strict declared parameter/result schemas,
runtime store and event ring execute; actors/transports are synthetic.

Changed canonical source, unknown revision and disabled assertions refuse before
fixture creation or upstream execution. Portable 422/runtime 15/checksum policies
pass again. This is not HTTP/WebSocket authentication, real owner/Pi/worker/room
or production acceptance. No baseline variant/hash/absence waiver, Android input,
phone state or live service changes. Full final-head hosted, used-handler closure,
production upgrade/publication and all original audit rows remain required.

[Exact cases, source and reproduction](contracts/2026-11-12-current-stable-authority.md).

## 12 November 2026 - real loader/start-entry checks and complete hosted gate

The exact stable 3b42157 source probe now passes 87 cases, retaining all prior 77
and adding five real loader-helper and five public-start-entry/PM cases. Real
Python import locks and worker handoff are exercised with an explicit synthetic
socket-module body. Startup executes the actual public wrapper and PM suppression
with stopping runtime/installer/input adapters. No package operation, actual stdin
read or live listener occurs. 55 critical source guards and 949 loaded module
hashes bind the clean checkout; no unexpected audit denial occurs. Tampered new
PM source, unknown revision and disabled assertions refuse before fixture creation.

Hosted Android d50518c independently passes the complete standard gate: 1,132
API26 and 1,133 API37 unique methods from all four raw partitions. Artifact hashes,
identical APK bindings, inventories, disjoint unions and exact hosted summary
reproduction verify. The five-class/eleven-method external-model gates remain
separate. The f9 failure stays failed; the newer workspace-test source needs its
own full exact-head gate. Portable 422/runtime 15/checksum policies pass again.

This changes one Python probe and documentation; Android/native/build inputs and
the phone/backend are unchanged. Both newly owned review emulators are normally
stopped with disks/evidence retained; API37 guest boot remains unverified. Current
stable 40/inspected-main 100 findings and complete source-dependency review remain;
these probes add no compatibility waiver. Full canonical transport/live Pi and
worker/project effects, production upgrade and publication remain open, together
with every unresolved original audit row. Beta.9 is still unpublished.

[Exact source, adapters and complete hosted evidence](contracts/2026-11-12-native-loader-startup.md).

## 12 November 2026 - current stable authentication and clean release inventory

The final repository probe passes77 distinct cases against exact stable Hermes
3b42157: native sign-in/refresh, isolated history, private-grant refusal/routing,
saved-gateway callback,20 deployment-header/cookie cases and five actual async
admission/client-accounting cases.48 critical Git blobs, clean source HEAD and
946 loaded project-module hashes bind the fixture. Unknown source/revision
controls refuse before fixture creation. Synthetic identities/captured peers and
an explicit downstream handler adapter remain; this is not Pi/Android/TLS/full
canonical-socket or PM server-start acceptance. Earlier failed fixtures remain.
No compatibility baseline variant or used-handler waiver is added.

Clean main f9e3835 builds with1006 JVM/96 reports, lint0 errors51/50 warnings,
original signing/package/version identities and complete native/DEX alignment.
Fresh OSV query at16:39 UTC covers150 Maven versions with no matching known
advisories; the pinned native query also returns none, within index limits.
Private release inventory verifies95 dependency inputs against strict metadata,
32 packaged native files,183 CycloneDX1.6 components, certificate, checksums and
local build provenance. Six prepared files are local only, not a GitHub release.

Portable422/runtime15 policies pass. Fresh stable40/inspected-main100 findings
remain; the inspected main pin is2bfa6b0. Full hosted Android coverage, complete
dependency/semantic review, original-key physical production upgrade/live checks
and publication/download verification stay open. Prior phone retention and all
original worker/project/integration audit requirements remain intact.

[Exact scope, source and artifact identities](contracts/2026-11-12-current-stable-auth-release-inventory.md).

Android 8.0/API 26 minimum; compile/target API 37. Foreground local-only speech needs Android 12/API 31 plus an installed service/model. System recognizer and TTS availability vary by device. Network speech is explicit; physical audio quality is not inferred from text/policy tests.

The app follows the [official Hermes API server reference](https://hermes-agent.nousresearch.com/docs/user-guide/features/api-server/) and the upstream gateway/pending-control contracts reviewed during these milestones. No minimum Hermes version string can establish all feature support across changing/forked installs: authenticated capability discovery chooses native sessions/Runs, session streaming or OpenAI-compatible fallback. Unsupported routes remain explicit. Exact unknown-run acknowledgement is exposed only when advertised. Jobs use documented bearer-protected routes after per-connection opt-in; no invented `jobs_admin` capability is assumed.

API-owned sessions support replies and advertised controls. Session inventory/history reads also include Desktop, Discord and other origins in the selected profile; their write controls remain disabled. Shared write ownership is outside scope. Compatibility completion responses do not prove tool/run completion. Native Runs support persisted request keys and sequence-based manual resume; expired receipts/event buffers require server review. Jobs preserve unedited fields. MCP OAuth and dashboard native sign-in use the separate reviewed management bridge. Generic file input, a remote agent backend, automatic approvals and a server-push service are not included. Structured image history and native image picking are available on the development branch; the reviewed share target is implemented.

The shipped Demo is a local simulator; fixture acceptance remains separate from real-server behavior. The owner's private Hermes setup has verified phone connection, existing-history access, a fresh reply and stored-project reads within the beta.8 release scope. Read-aloud and stopping it on leaving Voice were owner-confirmed; on-device-only recognition is unavailable with that phone's installed service. Six physical offline model/helper cases have separate earlier-debug evidence. This is not blanket live-integration or final beta.9 production-upgrade acceptance. See [current features/figures](FEATURES.md) and the dated [validation records](VALIDATION.md).

The Signal Grove `1.1.0-beta.3` preview includes read-only `GET /health/detailed`, `/api/model/options`, `/v1/skills` and `/v1/toolsets`, exposed when their endpoint entries are advertised. Each configured prefix and bearer credential is retained. A successful HTTP diagnostic response may report degraded readiness. The catalog includes unavailable/unauthenticated providers and optional capability/pricing hints; those are server metadata, not a guarantee of runtime availability or cost. Integration execution still happens on Hermes using its configured API-server toolsets.

Schema 5 preserves earlier sessions/receipts while adding a request hash and optional stable channel key. Full requests are bounded to 10 MB outside Room rows; text messages are capped at 64000 UTF-16 code units. The exact header/body is reused on a missing-ID Runs recovery within the existing 23-hour client window. The server's retention/admission guarantees still govern replay. Structured image history, native image picking and request-envelope support are implemented; the reviewed share target is implemented. Requested model overrides are implemented.

Requested `model`, `provider` and `model_options` are now supported on Runs, session chat and compatibility requests when model-option support is advertised. The client emits only the documented reasoning enabled/effort and service-tier option fields. No model/provider SDK or provider credentials are installed on the phone. Choices are requests; session locks, routes and server/provider validation still apply. Advertised per-session locks, forks and active-run steering use exact acknowledgements and durable no-replay operation receipts. Schema 6 adds bounded cached metadata and these receipts. There is no verified clear-lock route. Forking marks the original session branched on Hermes. Steering acceptance is not execution completion. Legacy compatibility chats keep local history and cannot target native session controls without verified native identity.

Android 17/API 37 requires explicit local-network permission for LAN/private-address connections. Settings can request it or open system app permissions; denial does not block public internet endpoints. Permission-aware DNS also detects public-looking names resolving to private addresses. Loopback traffic remains device-local. The operating system enforces permission changes on sockets; a socket blocked after revocation may still surface as a generic network timeout. No permission dialog is launched from startup, a worker, or an uncertain operation replay.

Schema 7 adds tool call/generation/sequence identity, bounded public subagent metadata, response accounting and separate run accounting records. Earlier activity migrates without invented call IDs or usage. Streaming and GET accounting share the durable submission guards. Accounting imports do not guess associations between server message IDs and local response IDs; their run/turn records remain available separately after transcript replacement. Runtime provider/model fields come from runtime metadata, not the top-level requested-model echo. Server token counters can be cumulative; absent counters are never rendered as zero, and no provider cost is calculated from a catalog price. Public child usage/cost fields are displayed when supplied. Live provider fallback and accounting remain unverified.

Schema 8 preserves existing messages/accounting and adds bounded image references. Inline images are normalized into private files rather than SQLite rows; plain JSON strings are never guessed to be media. Server history can contain up to eight image parts per message within the mobile response/memory limits. Native Runs uses an array of user messages whose content contains image parts; session chat uses parts directly, and compatibility history uses per-message content. Frozen requests retain the full exact encoded body independently of display-cache files. A missing/unsupported image in compatibility history cannot be silently removed from the next request. Large pages can retry smaller read-only GETs; mutations retain their no-replay policy. Generic uploaded files, host-file retrieval and arbitrary artifact routes remain unsupported.

Native picking uses existing AndroidX Activity APIs without broad storage/camera permissions or a new provider SDK. Up to three content-URI images can be staged; document fallbacks may allow selecting more, so the app checks the count again. Staging is local, cancellable, scoped and ephemeral. A complete encoded request remains separately frozen for recovery; explicit retry can restore its original JPEG pixels rather than recompressing them. Decoder/source limits and the 10 MB frozen-request limit still apply, especially to compatibility transcript replay. Picker contract dispatch is tested with an intercepted Android result and a test-APK-only provider containing generated pixels. This does not establish physical gallery/cloud-provider/camera behavior or live vision-model support.

The Android share target advertises image MIME types only. It receives transient content-URI access, bounds/validates the selection and caption, and requires an in-app target review before staging. It does not infer a server/session from untrusted intent extras or submit a run automatically. The activity uses a single task instance for warm shares; pending/consumed share state is explicitly restored. Tests launch real Android share intents against the existing activity with generated fixture URIs, including recreation before and after review. Sender-specific URI grants, real galleries and process-death/provider behavior still need physical/live checks.

Named connection profiles are local mobile identities bound to exact API URL/token pairs, distinct from Hermes server profile selection. Credential rotation creates a new scope. Old cached history is available read only after credential removal; uncertain work remains attached to the original credential. The separate native management bridge verifies dashboard identity and requires explicit authenticated server-profile selection. See [management contracts](MANAGEMENT.md).

## Stable v0.22.6 source recheck

During this implementation, stable moved to [v0.22.6](https://github.com/NousResearch/hermes-agent/releases/tag/v0.22.6), commit `f0d94882e89ab8d4098b5bb2f166adfb9ee0a0ab`. Static API comparison found no removed used routes, changed used flags, changed cron limits or removed used job-update fields. The removed browser-extension/artifact routes were already outside the mobile protocol. MCP toggle/delete/test route bodies and acknowledgements are unchanged; the MCP callback helper now resolves public URLs from the listener state. Native authentication now limits provider selection to interactive providers and records native-issued sessions before allowing their refresh. Mobile already exchanges native codes and never imports browser/provisioned sessions. Source inspection found no required change to those implemented wire contracts; this is not live interoperability certification. The new dashboard cron create fields `timezone`, `grace_minutes` and `catch_up` belong to the upcoming typed automation contract work. Historical audit evidence remains pinned and unchanged.


Reviewed host agent-plugin installation uses the scoped gateway contract and the inspected commit guard, without force or ref override. Optional activation details remain separate from mandatory installation acknowledgement; unknown replies are never replayed automatically. Desktop UI components are not hosted on Android. Reviewed enable/disable is implemented with canonical keys and separate configuration readback. Reviewed directory removal is implemented with exact profile-root proof and separate reported-absence checks. Reviewed updates now support separate capability/caution decisions with explicit unbound-proposal limits, durable acknowledgements and catalog metadata readback. Git revisions remain unverified; separately reviewed non-secret settings now use one-key typed writes with private transient values and distinct ACK/readback. Environment credential save/removal now uses separate reviewed profile-bound dashboard routes, with metadata-only reads, blank replacement input, no secret reveal/probe and durable acknowledgements distinct from exact-value verification. The pinned listing cannot reliably verify dotted settings. See [management limits](MANAGEMENT.md#reviewed-agent-plugin-installation).


Host model inventory uses separately authenticated management `GET /api/model/auxiliary` and `GET /api/model/options`, with explicit selected profile and pre/post profile-home checks. Its explicit catalog refresh can cause host provider probes/cache work and discovery persistence. Configured assignments, plugin effective inheritance, optional authentication reports and model IDs remain metadata; keys, endpoint URLs, raw warnings and unconsumed pricing/usage are omitted. Reviewed main assignment now uses scoped `POST /api/model/set` with explicit consent, durable single-send receipts, typed pre-assignment warning refusal/override and normalized acknowledgements. Reviewed auxiliary assignment, reasoning and reset controls are described below. MoA preset writes are described below. Phone requested runtime choices and session locks remain separate. See [management behavior and pinned contracts](MANAGEMENT.md#host-models-and-providers).

Management → Host models and providers now supports auxiliary writes through the same verified `POST /api/model/set?profile=<explicit-name>` contract. Both query and body name the reviewed profile; scope is `auxiliary`. Per-slot edits can keep the exact reported route while changing reasoning, select an eligible reported catalog model, or explicitly choose `auto` with an empty model. Bulk assignment sends an empty task; the dedicated global-reset action sends `__reset__`. No endpoint, API key, guessed revision or idempotency field is submitted. Slots not exposed by this dashboard assignment API (even if present elsewhere in Hermes defaults) are unaffected.

Reasoning **Keep** omits `reasoning_effort`; **Inherit** sends JSON null; **Disable** sends `none`; the seven canonical effort levels are explicit strings. Null is not the same as reset: Hermes writes an empty override for a slot with a shipped reasoning default (notably voice), whereas global reset removes overrides and restores shipped defaults/plugin inheritance. GET collapses some falsy/empty values, so an unreported reasoning field cannot prove raw-file removal or inheritance. Runtime/provider support is separate. Choosing auto alone does not fully reset a slot: same-provider and bare-custom assignments can retain endpoint/credential/API-mode overrides. The native read projection hides endpoint addresses and credentials; their undetected rotation can race a review.

Global reset removes each current dashboard slot's model pin, reasoning override, endpoint and endpoint credential/API-mode references while retaining other task settings. Built-in defaults and plugin inheritance can apply again. Both bulk operations target the host's slots at execution time, including plugin slots registered after the review/preflight; no server revision guard exists. Native reviews disclose this dynamic scope and list only the observed snapshot. A bulk assignment ACK can report a different affected-slot list, which is retained separately; reset ACK contains no exact affected list and the app never invents one. Fresh preflight refuses a changed visible inventory before claiming/sending, but cannot eliminate later races or managed-policy overrides.

Cost/data-training warning responses are exact typed known refusals, recorded without raw warning text. A separately reviewed, unchecked-by-default approval sends one new operation with `confirm_expensive_model=true`; no override is automatic or bound to an upstream warning revision. Shared Room management claims block other mutations while outcome is sending/unknown. Lost replies, cancellation, arbitrary HTTP errors, redirects and malformed/wrong-task acknowledgements stay uncertain and are never replayed. A captured ACK survives later readback failure/cancellation. Current metadata is a separate observation, not proof of exact persistence, credential removal, causality, plugin behavior or adoption by an already-running call. Receipt observation opens a fresh model read review and performs no automatic network call or mutation. Schema 9 and the existing app version are unchanged.

Primary source: [pinned scoped model routes](https://github.com/NousResearch/hermes-agent/blob/f0d94882e89ab8d4098b5bb2f166adfb9ee0a0ab/hermes_cli/web_routers/models.py), [assignment/reset helper](https://github.com/NousResearch/hermes-agent/blob/f0d94882e89ab8d4098b5bb2f166adfb9ee0a0ab/hermes_cli/web_server_config.py), [plugin inheritance](https://github.com/NousResearch/hermes-agent/blob/f0d94882e89ab8d4098b5bb2f166adfb9ee0a0ab/agent/auxiliary_task_config.py), [reasoning parser](https://github.com/NousResearch/hermes-agent/blob/f0d94882e89ab8d4098b5bb2f166adfb9ee0a0ab/hermes_constants.py), [defaults](https://github.com/NousResearch/hermes-agent/blob/f0d94882e89ab8d4098b5bb2f166adfb9ee0a0ab/hermes_cli/config_defaults.py), [credential cleanup](https://github.com/NousResearch/hermes-agent/blob/f0d94882e89ab8d4098b5bb2f166adfb9ee0a0ab/hermes_cli/config.py), [auxiliary runtime resolution](https://github.com/NousResearch/hermes-agent/blob/f0d94882e89ab8d4098b5bb2f166adfb9ee0a0ab/agent/auxiliary_client.py) and [named-provider resolution](https://github.com/NousResearch/hermes-agent/blob/f0d94882e89ab8d4098b5bb2f166adfb9ee0a0ab/hermes_cli/runtime_provider_custom.py). No upstream code was executed for source review. MoA configuration and provider device-code accounts are described below; credential pools are described below; fallback and live provider/host interoperability remain separate audit work.

Management → Host models and providers → **Mixture-of-Agents presets** supports explicit-profile `GET /api/model/moa` and `PUT /api/model/moa`. Opening the inspector is local; a separate read review includes normalized named presets/selectors/privacy plus the main/auxiliary/provider catalog read and its disclosed probes/cache/discovery effects. Required named fields, complete finite numeric values, boolean reference/preset states, no recursive `moa` slots, selector membership and consistent optional legacy flattened aliases are checked. There is no fallback to an invented empty/default map. Bounds are 128 presets, 64 references per preset, 4096 total references, bounded IDs and a 2 MB encoded write. Values outside those bounds are unsupported rather than silently truncated.

Edits remain local until a frozen complete-map review and new checkbox confirmation. Native controls support copying reported presets under a new nonduplicate name, removal while retaining at least one preset, default/configured-active selection or clearing, ordered reference add/copy/remove/movement/enable, preset enable, reference/aggregator catalog routes and canonical reasoning, nullable provider temperatures, nullable positive reference timeout, `user_turn`/`per_iteration`/canonical `every_n:N` cadence and `loud`/`silent` failed-reference disclosure. Temperatures may be any finite value; the timeout has no artificial five-minute cap. Null timeout inherits the host's uninspected auxiliary MoA-reference timeout. Existing routes may be retained without claiming usable credentials; novel routes require an authenticated/unrestricted catalog report. The MoA virtual provider cannot be nested inside a preset. These are configuration choices, separate from phone requests and running-session adoption.

The PUT is an authoritative full named map: omitted names are deletions, not a partial patch. Both query and body identify the explicit profile. No guessed revision/idempotency/approval flags, legacy flat payload, endpoint, API key or privacy-policy write is sent. The source merges surviving preset/aggregator dictionaries and preserves the stored root privacy-filter policy, but replaces reference arrays: hidden reference-slot extensions can be discarded. A new duplicate contains only the reported supported fields. These are source semantics, not an exact-file-preservation attestation. GET normalizes/repairs invalid stored configuration, and saving can persist the displayed normalized defaults. Another writer can race preflight. MoA PUT performs no model-selection warning guard or credential/inference validation; reference count, cadence, timeouts and reasoning can affect provider calls, spend and sharing. Full-map reviews disclose these effects and the provider/catalog read phases.

Two verified endpoint limitations are explicit. The response can report bespoke reasoning from a stored dictionary even though `MoaModelSlot.reasoning_effort` only accepts strings; a full round-trip would drop that value, so such a map remains inspectable with editing disabled. Also, `_merge_partial_save` deep-merges surviving aggregator dictionaries. The normalizer omits null reasoning, so it cannot clear a previously stored aggregator effort through this PUT. That specific default/clear choice is disabled, and the typed request refuses it. Reference slots are replaced as a list and can clear their reasoning; canonical aggregator levels can still be assigned. Privacy mode is shown read-only because this payload does not declare it. These limitations must be revisited if the watched server contracts change.

Fresh owner/home/main and full normalized-map checks plus selected catalog metadata precede one shared management claim and one PUT. Typed successful normalized configuration is durably acknowledged before readback even when it differs from the requested map; the inspector/receipt call out the different report. A later failed/mismatching/cancelled read cannot erase ACK. HTTP failures (including 422), malformed/contradictory replies, lost connections and cancellation after claim remain uncertain, survive recovery/chat clearing, and block MoA and other mutations across actor rotation. No automatic new-key replay occurs. Receipts keep public configuration fingerprints, selector/count reports and added/changed/removed names, not full maps, raw responses, secrets or unknown metadata. Observation opens a fresh read review without automatic network, MCP or write activity. The app version and Room schema 9 stay unchanged.

Primary contracts: [scoped MoA routes and full-map save](https://github.com/NousResearch/hermes-agent/blob/f0d94882e89ab8d4098b5bb2f166adfb9ee0a0ab/hermes_cli/web_routers/models.py), [typed payloads and timeout validator](https://github.com/NousResearch/hermes-agent/blob/f0d94882e89ab8d4098b5bb2f166adfb9ee0a0ab/hermes_cli/web_models.py), [normalization/defaults/recursion and cadence](https://github.com/NousResearch/hermes-agent/blob/f0d94882e89ab8d4098b5bb2f166adfb9ee0a0ab/hermes_cli/moa_config.py), [scope/lock order](https://github.com/NousResearch/hermes-agent/blob/f0d94882e89ab8d4098b5bb2f166adfb9ee0a0ab/hermes_cli/web_routers/_common.py) and [partial-save deep merge](https://github.com/NousResearch/hermes-agent/blob/f0d94882e89ab8d4098b5bb2f166adfb9ee0a0ab/hermes_cli/config.py). No upstream code was executed for static contract review. Live MoA/provider, managed policy, stored-extension and physical-device behavior remain unverified.

### Provider OAuth account controls

The native management surface now uses `GET /api/providers/oauth`, `POST /api/providers/oauth/{provider_id}/start`, `GET /api/providers/oauth/{provider_id}/poll/{session_id}`, `DELETE /api/providers/oauth/sessions/{session_id}` and `DELETE /api/providers/oauth/{provider_id}` with the explicit named profile and isolated management bearer. Dynamic device-code providers are supported; external CLI/unknown flows are explanatory and disabled. `/submit` is intentionally absent because the verified handler always rejects it. Polling is bound to an acknowledged original receipt, never a guessed session ID. Catalog status is not credential health; read hooks can probe/refresh credentials. Start ACK, provider approval, display-secret caching, cancellation and credential disconnect have distinct semantics; see MANAGEMENT.md.

The source watch adds both OAuth modules and selected credential-save/cleanup helpers: route/profile/provider ownership checks, catalog metadata, session TTL/locks/late bindings, background polling and cancellation/save guards are tracked with exact AST fingerprints. The baseline remains stable `f0d94882e89ab8d4098b5bb2f166adfb9ee0a0ab` with the existing two reviewed variants. Runtime/plugin code and the installed deployment remain outside static attestation. Credential pools are described below; fallback-chain editing is described below; detailed handoff inspection and real provider/hardware validation remain subsequent work.

### Credential-pool contract and scope

The client now uses explicit-profile `GET /api/credentials/pool`, `POST /api/credentials/pool` (`provider`, `api_key`, optional `label`) and `DELETE /api/credentials/pool/{provider}/{index}`. Current indices are one-based; the response has no removed/added credential identity or revision. Full structural preflight narrows stale selections but does not make index deletion atomic with review. Native receipts explicitly retain requested index/reviewed ID, never identify which secret was removed or treat count/absence as causality. Existing/custom canonical pool IDs are supported when safely addressable, with explanations for unsupported selectors. Native read/write reviews disclose mutable order, source cleanup/suppression, global-root fallback, profile shadowing, partial inventories and concurrent/private changes.

`config_scoped_to_thread` binds home and secret scope on a worker thread, using its live `_config_profile_scope` alias. The drift watch covers that binding/helper, destructive-profile guard, pool summary/routes/schema, relevant entry annotations/defaults and normalization/load/persistence/admin methods, auth-store merge/fallback/suppression, cleanup registry/plugin hooks, and borrowed-secret sanitization. Dashboard provider-minted native bearer sessions pass through the verified gated-auth/session middleware; that gate, token verification and public-path policy are now tracked too. Existing selected auth-store locks, native issuance and route-local guards remain tracked. These static fingerprints do not attest runtime policy, dynamic provider code, hidden secret identity, external CLI behavior or actual cross-profile effects.

Cleanup messages can include private paths or commands. Their original, typed response is scoped to one transient reviewed view and can survive a failed readback; receipts keep only message counts/availability. Values/labels/previews/raw messages never enter receipts, and returned commands are never executed by the client. No guessed reset/reorder/OAuth-pair routes or unreviewed shell actions are exposed. No dependencies, app version or Room schema changes are required for these controls.

During this chunk, latest stable advanced to [v0.22.7](https://github.com/NousResearch/hermes-agent/releases/tag/v0.22.7), commit `b200f5bc60e31588ba2cb60e288029c4a54ba5fa`. Current stable/main checks pass against the explicit v0.22.6 baseline; newly announced feature areas are triaged in AUDIT_FOLLOW_UP.md and remain part of the active audit. Compatibility of selected used contracts is separate from native coverage of every release feature.

### Saved fallback-chain contract

The native editor uses explicit-profile `GET /api/config?include_defaults=false` and `PUT /api/config`, with the exact same profile in query and `ConfigUpdate.profile`. The GET is unredacted in the reviewed source; only `fallback_providers` and `fallback_model` survive in the open view. The request is a narrow `config` overlay containing complete arrays for edited sections. Unrelated configuration is neither retained nor round-tripped. No defaults/schema/save-all request, synthetic revision or idempotency key is sent. The baseline remains v0.22.6 `f0d94882e89ab8d4098b5bb2f166adfb9ee0a0ab`; current v0.22.7 source was consulted separately.

Hermes merges primary then legacy valid rows and deduplicates canonical provider/model/normalized endpoint identities. The phone shows saved rows rather than manufacturing an effective runtime chain. It preserves aliases, duplicates, malformed rows, unknown extensions and inline credentials in untouched rows. Only edited sections convert a legacy single dictionary into an ordered array. Missing, null and scalar stored values remain distinct in preflight; an explicit edit/clear can replace a scalar section. Adding/editing supported rows validates bounded provider/model strings, optional HTTP(S) endpoint, known API mode and the chosen credential strategy. Unknown/malformed rows explain their field-edit limitation while allowing retain/reorder/removal. At most 200 rows per section and 500,000 characters of selected JSON text are accepted; saves are bounded to 600,000 characters. Oversized documents refuse rather than truncate.

The watch now includes `fallback_config.py`, `config_backend.py`, `config_worker_save.py` and `providers.py`, selected raw read/strict write/merge/template/default-normalization helpers, route late bindings/imports, `ConfigUpdate`, provider aliases, fallback resolution/order helpers and the runtime API-mode/credential binder. At that fallback chunk, the watch covered **954 selected AST fingerprints, 219 request-field fingerprints, 53 used management routes and 109 source modules**; current endpoint coverage is listed below. The two existing explicitly reviewed variants remain unchanged. Static checks do not attest remote backend policy, dynamic provider hooks, credentials, runtime adoption or a deployed server.

Existing API-mode and legacy `transport` values are preserved by default, including unknown string spellings. Explicit automatic clears both keys; explicit canonical selection replaces them with one `api_mode`. Endpoint/credential handoff is verified against the runtime binder and does not imply a live provider test.

Stored mode/transport display is bounded to 128 characters, credential reference names to 256, provider/model to their declared input bounds and endpoint URLs to 8,192. Unsupported/malformed rows remain opaque in the UI (including private review), retain their original raw fields and support reorder/removal without exposing oversized/control-bearing metadata.

### Custom endpoint administration contract

The client uses explicit-profile `GET /api/providers/custom-endpoints`, `POST /api/providers/custom-endpoints`, `POST /api/providers/custom-endpoints/{endpoint_id}/activate` and `DELETE /api/providers/custom-endpoints/{endpoint_id}`. The selected profile is in the query. `CustomEndpointUpdate` has no body-profile, revision or warning-override field; none is invented. Activation sends an empty JSON body; removal sends none. The independent management bearer/path prefix, concrete-profile guard, actor checks and exact home binding remain mandatory.

The read also obtains `GET /api/config?include_defaults=false`; raw `providers` and `custom_providers` plus a minimal `agent.reasoning_overrides` projection and shape flags survive for private preflight. Unrelated agent settings are discarded. The reasoning projection participates in save preflight only when imported metadata requests a shared reasoning write. They can contain credentials/headers/references and stay only in the open view. The endpoint catalog's `api_key_preview` is discarded. Parsing requires bounded, complete typed metadata rather than fabricating an empty list on failure: 200 endpoint rows, 2,048 models per row/8,192 total, IDs 256 characters, names 512, URLs 8,192, model IDs 2,048, reported modes 128 and 500,000 characters of selected private JSON. Fresh saves are bounded to 600,000 characters, 256 additional model IDs and positive explicit context limits through 2,000,000,000. No oversized document is silently truncated.

Existing IDs retain literal case/dots/colons/Unicode. JSON save can also preserve literal IDs unsuitable for URL segments; activation/removal explain their path limitation. New IDs use the backend's canonical ASCII slug rules, with an explicit reviewed ID and duplicate checks against visible rows, raw provider keys (including hidden/non-endpoint entries) and legacy names. Stored-provider writes require the selected exact object/key; legacy writes require a unique, unambiguous raw-name match and no hidden provider collision. Synthetic `direct-config` rows are views of inline main configuration, without independent mutation controls here. Unknown source/identity shapes remain explicit. These guards do not create a server CAS: concurrent writes after preflight can still replace a newly changed provider.

Saved `api_mode`/legacy `transport` are omitted by default; explicit empty mode clears both through the host helper. Fresh/clear/keep credentials are distinct, and explicit context/model additions follow the actual merge-only API rather than manufacturing unsupported removals. The watch now covers **1,005 selected AST fingerprints, 229 request-field fingerprints, 57 used management routes and 110 source modules**. It adds the `CustomEndpointUpdate` schema, its ten currently used fields, endpoint helpers/routes, exact late bindings/reexports/imports, generated environment names, identity/camel aliases, legacy conversion, preserved unknown fields and locked main-route sections. The subsequent probe and alias-adoption coverage is described below. The v0.22.6 baseline and two exact reviewed variants remain unchanged. Current stable/main source checks and fixtures are separate from real deployment/provider validation.

Reviewed custom-endpoint probes call the official dashboard validate route without inventing a profile parameter. The selected profile binds the local review and receipt; the host uses listener/process network/proxy settings for outbound model-list and minimal real inference requests. Only an explicitly entered fresh key is supplied. Stored endpoint credentials are not reused. Positive flags do not establish successful inference or credential/runtime health. Optional private reports remain in memory. Separate local actions stage a returned address, API mode, catalog or selected model; none sends a configuration write. A changed address clears the fresh-key draft and unsubmitted alias metadata. An unchanged normalized address is an explained disabled action and retains that draft. Staging is bound to the acknowledged probe, exact owner, inventory identity, probe inputs and entire current draft. Ambiguous metadata and catalogs that exceed editor bounds refuse rather than truncate. A typed negative probe report may still supply metadata; staging makes no health claim.

Explicitly staged `model_details` are immutable, bounded to 256 unique trimmed IDs in the selected model/catalog, and omitted entirely for legacy saves. Blank canonical/effort values keep host metadata. A nonblank selected canonical ID different from the alias changes the expected saved route even without a recognized effort. Only the seven strict bare levels or `none`/`false`/`disabled` request a lowercase profile-wide reasoning override. Same-as-selected canonical IDs are metadata only. The review reveals original/effective model and prior/new shared override privately, including when `make_default=false`; durable summaries contain only counts/booleans. Unsupported agent/override shapes, lossy legacy model conversion and nonobject canonical context targets refuse imported saves while retaining supported legacy edits. Clearing an unsubmitted import does not remove host metadata.

Readback checks canonical routing, requested model-map metadata, canonical context and any requested shared reasoning change. A managed policy can omit the override after accepting the endpoint save; the typed acknowledgement remains recorded and the difference is reported. Optional readback failure retains that acknowledgement without replay. Preflight is not a server revision/CAS guarantee, and configuration observation does not establish runtime/provider adoption. The expanded watch retains the original f0d94882 baseline and exact reviewed variants, with 1,024 handler fingerprints, 233 typed fields, 58 management routes and 112 source modules. It explicitly tracks `model_details`, its three row fields, the strict reasoning parser/constants, legacy normalization, writer and managed-save policy. Live Android-to-Hermes/provider validation remains open.


### Channel configuration and posture contract

The client uses explicit-profile `GET /api/messaging/platforms`, `PUT /api/messaging/platforms/{platform_id}` and `POST /api/messaging/platforms/{platform_id}/test`. PUT includes a matching body profile, optional typed enablement and only reviewed disjoint replacement/clear fields. The posture POST sends `{}` and no profile body; the official CLI HTTP proof verifies that shape. IDs preserve literal case/dots/colons/Unicode; IDs unsuitable for one path segment are visible with disabled mutation controls. A blank replacement is invalid locally because the host otherwise skips it. Managed policies, sequential partial writes, shared variables and hot-served adapter rebuild can affect the result. The exact typed save ACK is recorded before optional readback; only reported enablement/presence can be observed. Typed negative posture reports remain acknowledged. No vendor call, message delivery, exact credential identity or running-agent transition is inferred.

Mobile bounds: 128 platforms, 128 fields per platform, 4096 total fields; IDs 128 characters, names/prompts 512, descriptions/help 8192, states 128, URLs 8192 and private allowlist strings 16384. Six known home/provenance string fields are projected with 2048-character bounds each. Selected private list/home text is capped at 500,000 characters. Replacement/clear drafts are each bounded to 128 keys, 16,384 characters per new value, 200,000 total replacement characters and 250,000 encoded request characters. Secret-declared replacements require printable ASCII; non-secret values can use Unicode. Missing mandatory booleans, ambiguous duplicate IDs/keys and oversized/invalid values refuse rather than truncate or fabricate an empty catalog. Optional relay booleans remain compatible with older catalogs and are type-checked when present.

The expanded original-reference watch covers **1,552 selected fingerprints, 237 typed fields, 61 used management routes and 127 source modules**. It includes catalog/registry, explicit profile/env/managed-writer helpers, gateway liveness, authorization posture, secret-source scope, home metadata and relay metadata. Seven exact B200 metadata variants are documented in [the source review](contracts/2026-11-04-channel-relay-review.md). Existing original fingerprints and earlier reviewed variants remain. One newly introduced module is explicitly absent at the original F0 ref; its selected current metadata helper/import are exact reviewed variants. Historical refs missing a required current module produce incomplete/manual review. Runtime plugin/secret-source code, external CLI policy, managed deployments, TLS and physical/OEM/provider behavior still require their actual environments.


### Team Gateway account review

The implemented addition is `GET /api/messaging/relay`, whose official process-home scope deliberately has no selected-profile parameter. Positive relay metadata on the explicit selected-profile channel catalog is required before any private account request and is checked again afterward. A missing marker or mismatched platform set fails closed. This can make account reads unavailable on older/non-relay hosts even if they expose a similarly named route. The unlink DELETE is separately implemented below. Link-code creation and code-state GET are separately implemented below with original-capability and scope checks.

Relay limits: 128 platforms, 512 accounts per platform, 4096 accounts total; platform IDs 128 characters, account IDs/names/handles 512, URLs 8192, and a combined 500,000-character private account/bot projection. Mandatory arrays/string IDs, duplicate IDs, control characters, mismatched platform sets and oversized reports refuse without truncation or fabricated empty results. Unknown/missing manager strings remain read-only; malformed manager types refuse. Portal handoff requires explicit `portal` authority, a safe HTTPS destination, a separate approval and unchanged fresh scope/authority/URL.

The current watch covers **1,733 selected handler/schema/binding/import fingerprints, 237 typed fields, 62 management routes and 133 modules**. Six new source modules cover the relay router, control client, upgrade-token helper, connector URL conversion/diagnostics and Portal destination policy. Original source bytes were verified against primary Git blob identities; the original F0 baseline and every existing fingerprint/variant remain intact. Two additionally absent-at-F0 modules are explicitly recorded, alongside the earlier absent link module. The 48 exact new B200 AST variants and all limits are explained in [the review](contracts/2026-11-04-relay-account-review.md). Runtime transport, deployed identity and provider behavior are not certified by static matches.


### Reviewed Team Gateway unlink

The unlink addition uses the official process-scoped DELETE with no profile/body. The existing positive launch-home proof and exact selected account/authority/bot metadata are checked before claim. Only connector authority can unlink; Portal and unknown authority do not expose this control. Account IDs are at most 512 characters and platform IDs 128, with literal single-segment constraints. The strict ACK is `unlinked:true`, without requiring an invented account echo. Arbitrary HTTP errors remain uncertain because gateway/connector work can occur before a lost or failed response.

Exact targets use a separate encrypted cache bound to the original receipt and owner/home context, with 32 entries per exact signed-in profile and 128 total. Full/unavailable storage refuses before claim/send; no target is silently evicted or replaced. Clear/forget actions discard local details without mutating remote accounts or releasing pending guards. Room contains no account ID/name/handle/bot URL or hash of them. The current source watch covers **1,735 selected fingerprints / 237 fields / 63 management routes / 133 modules**, preserving all original fingerprints and prior variants. Two exact B200 unlink variants add the route/helper to the existing reviewed status/control chain. Eight source-mutation checks extend the offline suite to 90 cases. Positive live gateway/connector unlink and actual provider/TLS/physical/OEM behavior remain unverified; [the review](contracts/2026-11-04-relay-unlink-review.md) states the contract and race limits.


### Reviewed Team Gateway link codes

The code addition implements the remaining two relay routes: empty-object POST to `.../{platform}/link` and original-code GET to `.../link/{code}`, both process-home scoped with no invented profile. It preserves the positive launch-home proof and only permits connector authority. Typed pre-mint refusal classification is endpoint-specific and limited to two exact JSON 409 detail slugs; all ambiguous creation errors remain unknown.

Creation ACK is independent of optional code presentation and carries no redemption status; local **unverified** is not a reported pending state. Only an actual state response records pending/inactive/refused, with monotonic hidden-code handling. Inactive never proves linking. The original code is a bounded 256-character opaque, valid-UTF-8, non-whitespace single path segment, preserving Unicode and punctuation; exact command/platform matching is mandatory. Private codes, bot URLs, reasons and hashes of those values stay out of Room. Expiry-limited encrypted copies require exact original receipt/credential/actor/profile/home/mode bindings and cannot be silently replaced or evicted. Copy and reviewed bot opening require fresh pending/scope/expiry checks and resumed foreground, without sending a message or bearer to a vendor.

The watch now covers **1,739 selected fingerprints / 237 fields / 65 management routes / 133 modules**. Four exact B200 AST variants add router/helper creation and state behavior to the already reviewed authority/control/auth/bot chain, preserving every original fingerprint/source hash and prior variant. Sixteen negative source mutations extend the offline suite to 91 cases. All four added relay routes are now implemented within the stated scope and mobile bounds. Positive live gateway/connector/vendor and Android-to-Hermes/TLS/physical/OEM behavior remain separate validation; static matches and stopped-gateway HTTP proofs do not certify them.

### Team Gateway pending work across selected profiles

The verified relay routes use the process home and accept no profile query. Their unknown/sending local receipts therefore block new management claims across selected profiles at the same canonical dashboard address, independently of inference/native credentials. Ordinary other-profile uncertainty remains separate. Cross-profile receipt rendering is generic even for the same inference credential; explicit local review of a specific unknown relay receipt requires a fresh grant and current frozen review target, and never clears a sending record. No network payload, server contract, baseline fingerprint or schema changed for this local ordering fix. URL/proxy/DNS aliases and external clients remain outside the exact-address guard.

### Listener-scoped endpoint validation

CustomEndpointProbe joins RelayLinkStart and RelayUnlink in the exact-dashboard pending domain. Its verified HTTP handler accepts explicit probe values without a profile argument; no invented profile query/body field is added. Before-network and final-claim guards, cross-profile privacy, fresh local review and original history retention therefore span selected profiles at that same URL. Ordinary MCP probes still use their real profile scope; original OAuth flow-ID bindings remain unchanged. No server fingerprint, request field, route, private capability format, dependency or database schema changed for this local ordering fix.

### 7 November — Yuanbao plugin source review

Main981 moves Yuanbao out of the core channel enum/order into a catalog plugin
with two legacy aliases. The mobile client continues using server-discovered
IDs and explicit scoped reviews. Six exact AST variants now also require four
complete source-module identities; future helper/byte drift reopens review.
The original F0 contract and prior review evidence are preserved. See the
[pinned review](contracts/UPSTREAM_981791D_REVIEW.md) for hashes, controlled checks
and live-migration limits. This adds no mobile migration, installation or Pi
update. The original failed canary remains failed; new hosted gates are required.

The later main d4 installation-root/profile cleanup is reviewed in [its own record](contracts/2026-11-07-install-root-profile-review.md). It adds a separate exact byte vector, preserving981 and the original baseline. No native profile import/rename or project-workspace authority is implied. Complete final-source gates remain required.

The [AA sidecar response review](contracts/2026-11-07-sidecar-response-review.md) binds dispatcher/registry bytes and keeps the management socket outside server-request opt-in. Its11-case recurring probe is bounded, with synthetic contract/authority/thread components; it does not certify live authentication, native vault filling or desktop integration.552 JVM/27 local native per API pass; the interrupted API26 full cohort and final-source gates remain unresolved.
