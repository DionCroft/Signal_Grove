# Browser order activity v1

The order fixture exposes a read-only timeline for its single synthetic run. Android reads it through the [Hermes plugin RPC contract](https://github.com/NousResearch/hermes-agent/blob/77f21ebb8e2760abbf0bde8f6ecbba5499aa883a/tui_gateway/contracts/canonical.py) on the verified chat socket. The lab installer enables the plugin only in the disposable gateway home. Android enables the reader in a debug build on the local loopback connection after Hermes advertises plugin RPC. The plugin grants no browser, pause, or approval control.

## Read and replay

Call `plugin.signal-grove-browser-lab.timeline` with the canonical `session_id`, the selected `profile`, `run_id` or null, and `after` as a nonnegative cursor. Hermes must authorize the caller for that session. The plugin looks up only the registered fixture session. A different authorized chat has no run. The reply carries version 1, the session ID, and the run or null.

A run contains the opaque `run_id`, `profile`, `server_ms`, `heartbeat_ms`, `latest_sequence` and `events`. The timeline is bounded to 32 events. Each event has a one-based `sequence`, `at_ms` and kind. A read returns only later events for the given run. A new viewer can read from zero. Android verifies ownership, the same run ID, increasing sequence, transition order, and the review fields before displaying activity. It stops attempting the endpoint when Hermes reports that the plugin is unavailable.

| Kind | Evidence |
| --- | --- |
| `received` | The fixture received a native prompt admission. |
| `gateway_started` | The pinned gateway reached the synthetic inference peer for this prompt. |
| `catalogue` | The independent observer saw the catalogue load. The event carries the matching native tool start sequence. |
| `review` | The observer matched the displayed fields to the current fixture review. The event carries the completed tool sequence, review revision and typed order. |
| `saved` | The observer recorded one Save activation and the separate ledger recorded one submission and commit. The event carries the completed tool sequence. |
| `verified` | The independent ledger verifier and a fresh browser receipt agreed. The event carries the tool sequence and verified typed order. |
| `denied` | The fixture recorded the decline and the verifier found zero submits and writes. |

The typed order holds SKU, quantity, pickup, GBP and total in pence. The plugin returns no raw browser logs, page scripts, unreviewed HTML, credentials, or save grants. Event IDs come from the journal cursor. The gateway tool sequence links an event to its source without replacing the journal cursor.

The fixture controller updates the heartbeat separately from browser progress. Reading the timeline does not refresh the heartbeat. The card distinguishes a delayed gateway pickup, stale controller heartbeat and an unchanged step while the controller is still reporting. A pending review can wait without automatically being labelled stalled as long as the controller reports. Saving and verifying appear as separate states. The canonical admission receipt establishes conversation completion.

## Validate with Android

Copy the opt-in `BrowserGatewayWireTest.kt` fixture into the debug snapshot's Android test tree, assemble both APKs and install them on the dedicated emulator. Run the gateway order command using a new scratch directory and `--case phone_ack_lost_after_commit --android-adb $adb`.

The observer attaches from Android after the host socket closes at the recorded Save boundary. It checks the prior browser steps, then displays verification from the same run and successive journal event. The host checks the one saved order and original admission. The fixture's own controller makes the approval decision.
