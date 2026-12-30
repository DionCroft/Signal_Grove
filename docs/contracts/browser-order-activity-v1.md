# Browser order activity v1

The order fixture exposes a read-only timeline for its single synthetic run. Android reads it through the [Hermes plugin RPC contract](https://github.com/NousResearch/hermes-agent/blob/77f21ebb8e2760abbf0bde8f6ecbba5499aa883a/tui_gateway/contracts/canonical.py) on the verified chat socket. The lab installer enables the plugin only in the disposable gateway home. Android enables the reader in a debug build on the local loopback connection after Hermes advertises plugin RPC. The decision and control methods share a single ordered journal. The fixture controller owns browser execution and the save gate.

## Read and replay

Call `plugin.signal-grove-browser-lab.timeline` with the canonical `session_id`, the selected `profile`, `run_id` or null, and `after` as a nonnegative cursor. Hermes must authorize the caller for that session. The plugin looks up only the registered fixture session. A different authorized chat has no run. The reply carries version 1, the session ID, and the run or null.

A run contains the opaque `run_id`, `profile`, `server_ms`, `heartbeat_ms`, `latest_sequence` and `events`. The timeline is bounded to 32 events. Each event has a one-based `sequence`, `at_ms` and kind. A read returns only later events for the given run. A new viewer can read from zero. Android verifies ownership, the same run ID, increasing sequence, transition order, and the review fields before displaying activity. It stops attempting the endpoint when Hermes reports that the plugin is unavailable.

| Kind | Evidence |
| --- | --- |
| `received` | The fixture received a native prompt admission. |
| `gateway_started` | The pinned gateway reached the synthetic inference peer for this prompt. |
| `catalogue` | The independent observer saw the catalogue load. The basic flow records the tool start sequence. The four-step preparation flow records the completed catalogue tool and its typed page. |
| `review` | The observer matched the displayed fields to the current fixture review. The event carries the completed tool sequence, review revision and typed order. |
| `review_changed` | A later browser result replaced the open review. The event contains the new completed tool sequence, revision and typed order. This ends the run without a Save. |
| `paused` | The control transaction discarded the offer and any unconsumed Allow. |
| `resuming` | The controller must obtain a fresh browser review and new decision. |
| `saving` | The controller committed the handoff to the Save tool. A submit may be in flight. |
| `stopping` | Stop won before the handoff. The controller still needs to check the result. |
| `cancelled` | The controller closed the pending review. The observer saw zero clicks, submissions and rows, and a fresh receipt check returned 404. |
| `reconciling` | Stop arrived after handoff. Check the original receipt without another Save. |
| `saved` | The observer recorded one Save activation and the separate ledger recorded one submission and commit. The event carries the completed tool sequence. |
| `verified` | The independent ledger verifier and a fresh browser receipt agreed. The event carries the tool sequence and verified typed order. |
| `denied` | The fixture closed the run with zero submissions and orders. This label covers explicit Deny and controller refusals such as expiry or revocation. It cannot by itself establish who made a choice. |

The typed order holds SKU, quantity, pickup, GBP and total in pence. The plugin returns no raw browser logs, page scripts, unreviewed HTML, credentials, or save grants. Event IDs come from the journal cursor. The gateway tool sequence links an event to its source without replacing the journal cursor.

The fixture controller updates the heartbeat separately from browser progress. Reading the timeline does not refresh the heartbeat. The card distinguishes a delayed gateway pickup, stale controller heartbeat and an unchanged step while the controller is still reporting. A pending review can wait without automatically being labelled stalled as long as the controller reports. Saving and verifying appear as separate states. The canonical admission receipt establishes conversation completion.

## Verified receipt on the activity card

With `--receipt-card`, the disposable gateway advertises the integer `verified_receipt: 1` on every non-null run, including empty deltas. Only the terminal `verified` event must then carry `reference`, a string matching the entire pattern `ORDER-[0-9A-F]{12}`. The marker is independent of `controller_lease`. Unmarked v1 runs keep their original schema. A missing, changed or newly added marker during replay, a misplaced or malformed reference, a repeated verification or a different order invalidates the update.

The controller obtains the reference from a new receipt page. Before it publishes the event, the browser tool result, visible price, order fields, independent ledger and submit counts must agree. A Save click, redirect, assistant message or completed prompt alone cannot populate the reference. The earlier `saved` step still says verification is pending.

For a verified order, Android shows the receipt number and reviewed fields, including the exact total. A declined order has no receipt. The card explains which result to trust if the reply disagrees. This guidance is fixed for those outcomes. The app does not classify arbitrary text or replace the chat transcript. No reply grants another submission. See the [isolated trials](../../scripts/browser_order/README.md#test-a-contradictory-final-reply).

## Prepare an order from the Android activity card

In the [opt-in emulator run](../../scripts/browser_order/README.md#prepare-and-review-in-one-android-session), `phone_steps: 1` is stable for the whole run. It requires `verified_receipt: 1`, the default profile and the debug loopback connection. It cannot be combined with a controller lease. The binding is to the authenticated conversation and run. It gives no guarantee that a second socket for the same owner is absent.

The four page events come from completed gateway tools. Android offers one button per confirmed observation. It does not show a Save decision during preparation.

| Sequence and event | Confirmed fields | Permitted proposal |
| --- | --- | --- |
| 3 · `catalogue` | Four typed rows with stock, unit price, shipping and opaque row IDs | Choose the unique cheapest eligible line for three blue notebooks, including shipping once. |
| 4 · `item_selected` | Selected SKU, quantity and pickup both unset | Fill the quantity control with integer 3. |
| 5 · `quantity_entered` | Same SKU, quantity 3, pickup unset | Choose the Pickup B control. |
| 6 · `pickup_selected` | Same SKU, quantity 3, Pickup B | Request the order review. |

Each tap calls `plugin.signal-grove-browser-lab.propose` with the session, profile, run, sequence and a proposal containing the current revision, opaque element ID and operation. Only the fill operation includes a value. The plugin accepts one record per current page and refuses duplicate, expired and out-of-scope requests. The fixture consumes that record once before dispatch. It independently checks the selected row and form against the observed browser, then allows only the corresponding fixed program. A recorded proposal is no proof of a page change. The next confirmed event supplies that evidence.

A page expires 25 seconds after the original observation. Replaying it cannot extend that window. The Android controller rechecks freshness, connectivity, foreground state and device lock before sending. A local cancellation before transmission permits another deliberate tap on a still-current page. A server refusal or uncertain delivery closes that action on the current view. There is no automatic retry.

The first review must match the calculated order in full. A deliberate correction requires a new review and a new decision. An unexpected replacement ends the run. The existing decision protocol below is the only way to authorize Save.

### Why a review closed

Only a `phone_steps: 1` run may include a `reason` on its terminal `denied` event. This is a fixed value from the isolated controller after it has checked that nothing was saved. The card uses localized text for the value. It never displays arbitrary server text as the cause.

| Reason | What Android shows | What the fixture verifies |
| --- | --- | --- |
| `expired` | Order review expired | The open dialog reaches its deadline. No decision was recorded. The server independently refuses an expired choice. |
| `wrong_profile` | Order profile mismatch | A changed owner hides the previous card and its controls. The gateway rejects a mismatched profile before expiry. The original offer stays unchanged until the controller ends the trial. |
| `revoked` | Order approval revoked | Android recorded Allow once. The controller withdrew the site review before dispatch, so the recorded choice cannot authorize Save. |

A missing reason remains valid for explicit Deny. Older timelines have no reason field. Preserve their existing display and do not infer an owner decision from a bare `denied` event. Reject unknown values, misplaced reasons and any receipt accompanying a refusal. A delayed review or a second viewer cannot restore the closed offer. An independent ledger check must show zero browser submissions and zero orders. See the [isolated tests](../../scripts/browser_order/README.md#prepare-and-review-in-one-android-session).

## Review and decide

When the latest observation is a review, call `plugin.signal-grove-browser-lab.review` for the selected session, default profile, run ID and review revision. Hermes authorizes the socket for that exact session through its plugin RPC gate. A live offer includes an opaque one-use ID, operation, loopback destination, normalized order and expiry. The app compares the response to the observed page revision, shows the exact fields and destination, and checks the device is foreground and unlocked again before sending the decision.

Call `plugin.signal-grove-browser-lab.decide` with the same session and profile, the exact reviewed object and either allow_once or deny. The journal can record only the first choice. An identical call sees the original decision and a conflicting choice is refused. A late call cannot create a new decision. The plugin has access to its own inbox. The controller separately checks the deadline and applies the decision to the original site's review under the site's one-save transaction. Changing the site's revision or fields prevents the original decision releasing the new form.

The review RPC checks the current journal event and inbox in one read transaction. Plain requests and requests with an optional preview both return a null review after closure, or when the revision or order fields no longer match. An invalid profile request on its own leaves the active owner's offer available. When the fixture controller ends a refused run it retires the pending site review. The original decision, if any, remains available for retry acknowledgement.

A reconnecting client with an old form gets `changed` for either choice when no decision was recorded. If a choice was already recorded, repeating it returns `recorded` and the opposite choice returns `decided`. These replies describe the journal. Only the controller can authorize Save and it cannot release a closed review.

The isolated test uses a dedicated owner session. Production approvals and controller leases require their own verification.

## Exclusive control in the host lab

The optional `--controller-lease` experiment uses two authenticated peers on one synthetic owner's gateway. A third socket keeps the original admission open. Only the lab gateway process runs the [connection adapter](../../scripts/browser_order/lease_bootstrap.py). The ordinary plugin and non-leased Android test path keep their current protocol. In the Android handoff trial the emulator is both the prompt sender and the second controller.

The pinned [RPC dispatcher](https://github.com/NousResearch/hermes-agent/blob/77f21ebb8e2760abbf0bde8f6ecbba5499aa883a/gateway/session_plugin_rpc.py#L37-L53) checks the session and passes the session ID to a plugin. The adapter preserves that authorization and binds the authenticated WebSocket to calls to `lease`, `control` and `decide`. It checks the live connection registration, profile and both session control and approval capabilities. A claimed device name or a copied generation cannot establish ownership. The socket stays in process memory.

All `plugin.signal-grove-browser-lab.lease` operations include `session_id`, `profile`, `run_id` and `operation`. Every operation except `status` also requires the current timeline `sequence` and integer `generation`. The synthetic trial uses a 12-second lease measured against the host monotonic clock.

| Operation | Effect |
| --- | --- |
| `status` | Returns the generation and one of `available`, `held`, `busy` or `closed`. |
| `acquire` | Claims an available review or paused run and advances the generation. Repeating the claim never extends the deadline. |
| `release` | Retires an unsealed review and any pending Allow, pauses if needed and advances the generation. A denial remains final. |
| `seal` | Requires the exact `review_id`, a recorded Allow once and the same active controller. Closes the decision to reassignment. The site grant still needs independent verification. |

After a disconnect or timeout, the next lease check or guarded write detects the loss. Timeline reads alone do not trigger cleanup. A newly acquired controller must resume the paused run, wait for the actual replacement review and decide again. A reload fences older plugin workers. A bare write to this journal through the ordinary decision inbox fails closed.

While leased, `control` and `decide` also require the current generation. A recorded Allow is pending until sealed. The host waits during that interval and refuses a late handoff. After sealing, the same connected writer can still send Stop within the deadline. Before dispatch it retires the pending decision. Once Save has begun, the controller reconciles the original attempt and reports the verified outcome. No other lease action reopens a sealed review.

This is a single-profile experiment with preset corrections. See the [reproduction steps](../../scripts/browser_order/README.md#test-exclusive-control-across-connections) and [aggregate results](browser-controller-lease-v1.json). Direct page taps, arbitrary browsing and production handoffs remain outside this experiment.

### Android control handoff

The opt-in plugin adds the integer `controller_lease: 1` to each non-null `run`, including empty event deltas. The debug client validates the session, profile, run and event sequence before it reads status on the same connection. It rejects a missing marker mid-run, an unknown version, a generation moving backwards or a failed status read. The ordinary protocol has no marker. The browser channel remains restricted to the debug build, default profile and loopback lab.

The card shows **Another device has control** while busy. A release or timeout retires the unsealed Allow and pauses the original run. **Take control for 12 seconds** requires an explicit tap on a current review or pause. Only a new status observation of `held` enables changes. The controller polls leased runs every second and hides controls after four seconds without a fresh observation. It checks the foreground and lock state again at dispatch. The host enforces the actual lease expiry.

The review is bound to the observed owner, connection, generation, revision, order and sequence. A pickup change needs a new browser observation. Allow once requires a second RPC on the same connection to seal that exact review. Deny closes the decision immediately. After sealing, only the approving connection can receive `status: "closed"` with `stop_only: true` while the lease is valid and the journal still shows review or saving. That flag permits a Stop request only. It cannot reopen approval or grant another device control. A Stop during Save requires reconciliation with the order ledger. The [Android evidence](browser-controller-lease-android-v1.json) covers the emulator with a synthetic owner.

## A page replaces an open review

The controller can report `review → review_changed` only while the original review is current. The new document must have a different action, a higher revision and a later completed browser tool call. Its run, session, profile and Save destination must still match. The controller checks the visible order against the form and catalogue, cancels the replacement at the site, releases the original image and removes the outstanding decision, including any unconsumed Allow. The journal stores the new observation without creating an offer for it. The original action is already invalid at the site. A late decision returns `changed`. A Stop or an earlier Save handoff has its own reconciliation path.

Android closes the old review on receipt of this terminal event. The card compares the last reviewed fields with the new observation. It highlights changes in SKU, quantity, pickup and total and explains a revision change even if all four values match. The comparison dialog has a Close button and no decision or browser controls. A delayed response carrying the old offer cannot restore them. A reconnect can read the fifth event after the original four, read an empty tail after the fifth, or reconstruct the whole comparison from zero.

This is distinct from [a requested pickup correction](#correct-a-pickup). After a plain Resume the fresh order must match all previous fields. An explicit pickup correction permits only that pickup to change. Both require another review and decision. A rejected decision alone provides no evidence of which field changed. The lab emits the comparison only when it actually observes the later document.

## Review still

The debug client adds `preview: true` to the review RPC. Use the matching lab plugin. A caller omitting this flag receives the original typed response. An opted-in response adds a nullable `preview` alongside `review`. The decision always echoes only the original typed offer.

| Preview field | Required value |
| --- | --- |
| `version`, `mime`, `width`, `height` | 1, image/png, 480, 192 |
| `session_id`, `profile`, `run_id`, `review_id`, `revision` | Exactly the offer in this viewer on this connection |
| `sequence` | Journal sequence of the current review event |
| `sha256`, `data` | Lowercase digest and standard Base64 of the PNG, up to 24,576 decoded bytes |

**What the user sees.** Open the order review to see the typed item, quantity, pickup, total and destination. Only that secure dialog may display a still. A different session, changed review, disconnected viewer, expired offer or closed dialog removes the image. A malformed image leaves the typed fields available. A correction must obtain a new observation and a new decision. A still cannot trigger browser actions.

**What crosses the wire.** The controller captures the Chromium element containing the four reviewed values. It renders a second, offline comparison page from fixed markup and narrowly validated values. It releases the original crop only if the two PNGs are byte-identical and the document and pending site review still match. The comparison rendering is never a substitute for a missing capture. Altered text, obscured content and even a single extra pixel suppress the still. Browser chrome, links, form fields and the Save control lie outside the region. The [pixel checks](../../scripts/browser_order/test_review_preview.py) require the clean crop to return after each change is undone.

**Lifetime.** The controller publishes a bounded shared-memory buffer before the offer becomes visible. The plugin checks the session, offer, order, cursor, choice and expiry, validates the image and rechecks expiry before returning it. The controller clears the buffer after a decision, withdrawal, pause or stop and on run exit. A new client may request the same pending review. Historical events contain typed fields only. The Android viewer retains the compressed still in memory while the offer is active, and dropping the attachment clears the offer even if socket cleanup fails. Closing the dialog removes its decoded image from composition.

This check assumes a trusted, fixed lab executor and the known order layout. It provides no general-purpose redaction for arbitrary websites or isolation against another process with the same privileges. Do not expose this fixture or use a model to run arbitrary browser code.

## Control a confirmed step

Use the authenticated [plugin RPC channel](https://hermesagent.com/docs/developer-guide/plugins) on the same chat. The lab method `plugin.signal-grove-browser-lab.control` requires `session_id`, `profile`, `run_id`, `sequence` and `command`. Only a pickup correction also requires `revision`. Extra fields are refused. Use the last observed journal sequence. Android rechecks the attachment, foreground, screen unlock and selected conversation inside the serialized socket request. Only the debug loopback lab enables the card.

| Command | Current step | Next step |
| --- | --- | --- |
| pause | review | paused |
| resume | paused | resuming |
| `resume_pickup_a` or `resume_pickup_b` | paused after reviewing the other pickup | resuming with requested pickup and prior revision |
| stop | review, paused or resuming | stopping |
| stop | saving | reconciling |

A recorded response acknowledges the command. Read the subsequent events to establish the result. The next journal entry also serves as the command receipt. Identical delivery at the same cursor returns `recorded` without another transition. Different commands at a superseded cursor return `changed`. Malformed requests return `invalid`. Each response includes version 1. The client never resubmits automatically.

The controller and control inbox take the same journal write lock. A pause or stop at review removes the current offer before the controller can spend it. A recorded denial cannot become a pause. Resume asks Hermes to open the catalogue again through a new browser tool call. The observer checks the new document, destination, action, increased revision and visible order. A new offer requires a new decision. The controller grants the exact site review and commits the saving step before releasing the Save tool. Stop after that boundary requires reconciliation. A stale cursor cannot stop a later review.

The order ledger and activity journal have distinct databases. If the controller fails between commits or cannot verify a result, the recorded state alone cannot prove a save or cancellation. Preserve the uncertain result and inspect the ledger before any further action. The fixture limits waits, reserves journal space for completion and uses a deterministic peer. Production control leases, free-form corrections, process-death recovery and arbitrary browser interaction are outside this test.

## Correct a pickup

The paused card retains the last observed order. Selecting A or B changes a local draft. The choice has no effect on the browser until Resume. Selecting the original pickup requests ordinary Resume. A change of owner, run or journal boundary clears the draft. The controller accepts only the opposite preset and the exact positive integer revision of the preceding review. A retry has to match the command, revision and cursor. An ordinary Resume cannot acknowledge a correction.

The corrected `resuming` event adds `pickup` and `revision` to the usual sequence, time and kind. These describe the request against the old revision. Android shows it as pending. The next confirmed review must advance the gateway sequence and revision, keep the SKU, quantity, currency and total, and show the requested pickup. The controller uses a new native tool call and fixed lab inputs, checks the browser document and action, and issues a different offer. It refuses an Allow that disagrees with the lab task before it grants the site permission to save. A Deny can close an incorrect review. Stop during refresh prevents a new offer.

The [combined phone edit](browser-edited-pickup-v1.json) covers an explicit change of the requested pickup. After all four Android proposals have been consumed, the first review must match the original task at B. Pause retires that offer. Resume with A names revision 1. A new observed page at revision 2 and its own Allow once are both required. Before the site grants Save, the controller checks the consumed observations, edit history, original minimum and exact revised fields together. The order ledger, receipt and replay must all show A. Denying that fresh review submits nothing. A new page showing A without the owner's edit closes the run without a decision. The standard order check still requires B.

The [assisted cases](../../scripts/browser_order/README.md#correct-a-pickup-while-paused) allow one revision change per trial. Only Pickup B satisfies the original benchmark. These cases provide no evidence of unaided model accuracy. The plugin and Android fixture must be from the same snapshot for the additional commands.

## Delayed activity

The [warning trials](browser-order-delay-evidence.json) hold a real activity boundary for at least 15 seconds. The client reads the timeline repeatedly. The test requires the last confirmed step, elapsed time and exactly one applicable warning to be visible, with no review button yet.

| Held observation | Heartbeat | Expected card |
| --- | --- | --- |
| Received, before the inference peer accepts the request | Advancing | Still waiting for Hermes to pick up the request |
| Catalogue opened | Stopped | Browser runner stopped reporting |
| Catalogue opened | Advancing | No new browser activity |

The gateway has already admitted the prompt in all cases. The first hold simulates delayed pickup by blocking the deterministic peer before it processes the request. The two catalogue cases hold publication of the next confirmed observation while the browser can continue. They isolate controller reporting from the socket and page transport. No phone poll can refresh a stopped heartbeat. When confirmation resumes the warning must clear, the same run and prior events must remain, and the fresh review must lead to a single approved receipt.

## Cold Android recovery

The opt-in restart trial tests Android process loss separately from a socket reconnect. An Android 8 emulator submits the prompt, approves the exact offer and observes Save. It persists the gateway replay cursor and pending admission in Room. The controller verifies the committed order and that readback and the final reply are still pending. It checks the emulator identity and debug process ID, stops the debug package and verifies that its process is gone.

Hermes completes a fresh receipt readback while the app is absent. A separate instrumentation process receives just the synthetic lab login, conversation address and isolated database name. It signs in again, takes a reviewed attachment from the stored cursor and reads the timeline from zero. It must match the terminal receipt to the stored admission and replayed message, verify the card and clear the pending state. Only the host compares both processes' observed identifiers. The second process has no test prompt, approval, prior order, run ID or checkpoint supplied as input. [Reproduction steps](../../scripts/browser_order/README.md#recover-after-the-android-process-ends)

## Recovery with zero connected viewers

The [complete disconnect trial](../../scripts/browser_order/README.md#disconnect-every-viewer) uses the existing loopback gateway and default profile. It exercises an interactive session with a running turn. The gateway, browser, fixture site and deterministic inference peer stay up. All user-facing WebSockets close, including the harness connection. The [pinned WebSocket implementation](https://github.com/NousResearch/hermes-agent/blob/77f21ebb8e2760abbf0bde8f6ecbba5499aa883a/tui_gateway/ws.py#L1243-L1277) logs closure after disconnect handling. The fixture counts accepts and closes, requires a continuous empty interval of at least 1.5 seconds on the monotonic clock, then checks the duration independently against the log. No extra socket watches the gap.

- **While awaiting approval**, the initial Allow is unsealed. A replacement socket attaches to the same session and checks ownership. The check retires the pending decision and pauses the run before the 12-second lease timeout. The new controller must request another review and make its own decision.
- **After Save**, the fixture holds the next browser tool until every viewer has left. The original turn opens the receipt on a fresh page. The verifier checks the order independently before a viewer returns. Both the receipt tool request and result must fall within the empty interval in the persisted transcript. A signed reconnection uses the prior replay cursor and epoch, then checks the stored session, original admission and terminal receipt. Re-reading the journal from its final cursor must produce no new events.
- **After Android process loss**, the test terminates the emulator debug process with the Android checkpoint already saved. A fresh process reopens the original conversation and obtains the pending admission from app storage. The harness supplies no new prompt or approval.

The [public aggregate](browser-disconnect-v1.json) omits log lines, session identifiers and exact timestamps. This test covers a short interruption within the gateway's session retention window. Gateway restart, network partitions without a close event, extended absence and physical-device handoff require separate evidence.

## Validate with Android

The [physical USB fixture](../../scripts/browser_order/android/device/README.md) uses a separate test-only APK pair. It runs the same Android decision test in one foreground window. The host verifies the USB transport and packages before creating a temporary loopback mapping with no rebinding. A readiness marker permits opening the empty test window. Only the resumed activity may display the card. The marker never carries a grant, prompt or completion. Android uses the synthetic account and the same canonical gateway methods as the emulator. Only the order controller can release Save. The host records `physical_usb_lab` after the Android assertions and gateway checks finish. Instrumentation failure, a missing result or a lost mapping fails the trial.

The [foreground rehearsal](../../scripts/browser_order/android/device/README.md#prepare-an-order-and-recover-the-receipt) runs that same pair on the dedicated API 26 emulator. The host pins the Android transport, checks the installed package hashes again before process changes and records the transport and both digests. The audit requires the operator to supply the matching pair and transport. This is a consistency check against the host records. It does not attest the hardware independently.

In the combined foreground trial a process restart and a full viewer gap must occur together, only after the lost Android acknowledgement. The recovery process signals readiness separately before the host reopens the test window. Reopening conveys no approval. The fresh process must recover the original receipt using the saved checkpoint. The [eight-case record](browser-foreground-recovery-v1.json) covers the emulator.

The following procedure is for the regular debug emulator.

Copy the opt-in `BrowserGatewayWireTest.kt` fixture into the debug snapshot's Android test tree, assemble both APKs and install them on the dedicated emulator. Run the gateway order command using a new scratch directory and `--case phone_ack_lost_after_commit --android-adb $adb`.

The observer attaches from Android after the host socket closes at the recorded Save boundary. It checks the prior browser steps, then displays verification from the same run and successive journal event. The host checks the one saved order and original admission. The host test client supplies the decision in this observer scenario.

Add --android-review to exercise the order from Android. Its instrumentation sends the prompt once and uses the real review dialog. In the saved-order case it drops the app socket after Save and before the final reply, then reopens the same session and recovers the original admission and verification event. Run once with --case phone_ack_lost_after_commit and separately with --case deny. The gateway runner also supports expired, changed_review and wrong_profile as separate host fault cases.

For control checks, use `--android-review --android-adb $adb` with a fresh scratch directory for each individual case. Choose `--case pause_resume`, `--case cancel_before_save` or `--case stop_during_save`. The last case holds the site's HTTP confirmation after commit until the Android control reaches the gateway. A test-only synchronization marker controls the timing. The app still verifies the order through the authenticated gateway.
