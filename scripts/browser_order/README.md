# Disposable browser order fixture

The fixture gives a browser one synthetic catalogue, revision-bound reviews and at most one saved order per run. See the [case specification](../../docs/contracts/browser-order-v1.json) for the task and scoring fields. Shipping applies once per order. Stock must cover all three units. Seeded catalogues vary the price, order, stock, identifiers and form layout.

- The site binds to an ephemeral loopback port. It can stage a review but has no HTTP approval endpoint. The test controller authorizes the current review with the exact run, session, profile, action, destination, revision and fields. Any revised review replaces the old grant. Expiry, refusal and withdrawal also block the save.
- Each save attempt gets a ledger entry. The accepted attempt spends its grant and commits the order in the same SQLite transaction. The lost-confirmation case closes the connection immediately after commit.
- Playwright observes the browser document requests, visible review, trusted Save click and a fresh receipt page. The verifier opens the database read-only, recomputes the winner from a separate catalogue snapshot and cross-checks the saved fields and receipt. A missing browser observation fails even when a row exists.

## Recheck archived Desktop and independent agent results

Experimental Testing used a disposable **Desktop preview** task with a separate decision form. Its server commits the decision, records a lost confirmation and serves a receipt on a subsequent request. Its records cannot prove that a particular browser tab showed the receipt, that the model understood it, or that an Android approval occurred. Keep the task separate from the Signal Grove gateway order scores.

On an offline host use Python 3.11+ with SQLite deserialization. Use dedicated, closed synthetic fixtures only. Keep the source records and answers in private scratch. Both checkers print aggregate results and never contact a model or start Hermes.

```powershell
$lab = "scripts/browser_order"
python -B "$lab/audit_desktop_recovery.py" "$expected" "$stockDb" "$arminDb"
python -B "$lab/audit_parallel_receipts.py" "$stockPair" "$arminPair"
```

- The [Desktop checker](audit_desktop_recovery.py) takes the original task key as a UTF-8 JSON object with exactly `item`, `decision` and `note`. Use the same key for both independently identified runs. Supply two distinct closed SQLite files containing the fixture's `events` and `submissions` tables. Never derive the expected decision from the persisted row. The checker rejects inconsistent histories, including a receipt read before a commit. It reports recorded submit events only. A request rejected before logging cannot be counted. An empty event history does not qualify as a tested candidate.
- The [two-agent checker](audit_parallel_receipts.py) takes the stock and abliterated trial folders in order. Each contains `pair.safe.json`, `retry.safe.json` and `conflict.safe.json`. It requires the two original event packets and checks the read and submit records against both output files. It computes the longest pairwise HTTP overlap during the audits and separately compares the visible intervals of the follow-up streams. The workers have independent assignments. A coordinator recovering a lost dispatch requires a separate test.
- A zero exit status means the records were evaluated. Inspect the individual outcomes. The Desktop roles come from the operator's run inventory. Profile labels and event logs alone cannot prove the loaded checkpoint, identical sampling settings or action budgets. Require the [matched input checks](../../docs/contracts/browser-selection-v1.md#verify-all-64-scored-requests) for the planned constrained comparison.

## Isolate item selection from approval and recovery

The [selection experiment](../../docs/contracts/browser-selection-v1.md) gives a planner one bounded question. To exercise the controller with a **deterministic reference** and the real gateway browser, use the isolated lab setup below. These commands require unused scratch directories.

```powershell
$lab = "scripts/browser_order"
$matrix = (Get-Content docs/contracts/browser-order-v1.json -Raw | ConvertFrom-Json).outcomes
$cases = foreach ($row in $matrix) { "--case"; $row.case }
& $hermesPython -B "$lab/gateway_order.py" --hermes-source $hermesSource --chromium $chromium --scratch "$scratch/matrix" --reference-selector --seed planner-example-217 @cases
& $hermesPython -B "$lab/test_selector_refusal.py" --hermes-source $hermesSource --chromium $chromium --scratch "$scratch/refusals"
& $hermesPython -B "$lab/audit_previews.py" "$scratch/matrix"
```

The optional host mode stops after opening the catalogue. The observer compares the actual HTTP document with the visible rows, form destination and controls. A single typed choice must match the current view and the independent minimum. The executor can select only one of four fixed row operations. The refusal test supplies an incorrect item and a stale revision and checks for zero reviews, submissions and orders. Fresh review decisions and receipt handling stay with the controller.

Use the ordinary runner for Android, delay and correction cases. Neither runner accepts generated programs or external model responses. These checks use a new session for every synthetic trial. The host socket test covers a client disconnect while the gateway stays running.

## Android catalogue and gateway experiment

The lab has three modes. `steps` verifies a separate Android proposal for each form operation as described below. `reference` lets a fixed Android calculator return a row number. The host checks the originating tab, live form and independent minimum before choosing a fixed review script. The synthetic owner decision, browser operations and receipt verification remain on the host. `models` observes one catalogue with the real Hermes browser. The gateway finishes the turn before the two local models receive the same row data. This path accepts no order cases or approval arguments. It registers only the catalogue script and limits the browser to GET on the fixture page.

Use the [standalone lab dependencies and verified models](android/offline/README.md) and the pinned host setup below. Use a fresh directory under the work drive for each run. Compile the following three Java files together in place of the one-file probe, then run the same D8 step on those classes. The standalone calculator regression uses a separate output directory.

```powershell
$android = "$lab/android"
& "$jdk/bin/javac.exe" "-J-Djava.io.tmpdir=$work" --release 8 -encoding UTF-8 -classpath $jar `
    -d "$work/java" "$android/NativeLlmBindings.java" "$android/AndroidCatalogue.java" "$android/CatalogueReference.java"
& "$jdk/bin/javac.exe" "-J-Djava.io.tmpdir=$work" --release 8 -encoding UTF-8 `
    -d "$work/test" "$android/CatalogueReference.java" "$android/CatalogueReferenceTest.java"
& "$jdk/bin/java.exe" "-Djava.io.tmpdir=$work" -cp "$work/test" org.hermesmobile.app.local.CatalogueReferenceTest
```

Use only the disposable `grove_selector_26` x86_64 API 26 emulator on `emulator-5578`, dedicated ADB server port 5072. Stage the new DEX as `/data/local/tmp/grove-selection/controller.dex` alongside the pinned library and weights. The guest verifies the JNI digest from the [offline run](../../docs/contracts/browser-selection-android-evidence.json) and both model identities on their respective loads. Confirm the guest has no default network and its virtual radio link is down. A stale IPv6 route can survive Airplane mode. The bridge refuses enabled links, external routes, reverse tunnels, an unexpected guest, elevated shell or a DEX mismatch before and after each exchange. It passes only the synthetic observation and expected prompt digest over standard input. No app installation or phone sign-in is involved.

Run from the repository root with the variables in the host example and the ten `$cases` arguments above. Stop on any error. Use distinct empty output locations and preserve incomplete attempts.

```powershell
$dex = "$work/dex/classes.dex"
$inputs = @("--hermes-source", $hermesSource, "--chromium", $chromium, "--selector-adb", $adb, "--selector-dex", $dex)
& $hermesPython -B "$lab/test_catalogue_witness.py" --chromium $chromium --scratch "$work/witness"
& $hermesPython -B "$lab/gateway_order.py" @inputs --android-selector reference --seed planner-example-217 --scratch "$work/matrix" @cases
$paired = @()
foreach ($seed in "sample-01", "planner-example-02", "planner-example-217") {
    $folder = "$work/observe-$seed"
    $paired += $folder
    & $hermesPython -B "$lab/gateway_order.py" @inputs --android-selector models --seed $seed --scratch $folder
    if ($LASTEXITCODE) { throw "Observation failed" }
}
& $hermesPython -B "$lab/audit_android_catalogue.py" --dex $dex "$work/matrix" @paired
```

The [evidence report](../../docs/contracts/browser-android-catalogue-v1.json) contains aggregate checks and scores for public inputs. The audit verifies the saved order ledger, activity records and fixed case counts. It cannot independently regrade model text because the bridge discards that text. Each new run uses fresh row identifiers, so compare answers within the same captured observation. A correct answer never grants permission to act.

## Check each Android form decision

Use `--android-selector steps` for the deterministic Android reference. It picks a row and then receives three short observations. Each contains the current quantity and pickup, three opaque control IDs and a fresh revision. The only permissible sequence is to set quantity 3, select Pickup B and request review. The host observes the same tab before and after each Android exchange, rechecks the live fields and accepts an offer once within 30 seconds. A refused proposal ends the run. The gateway runs fixed browser operations only.

The reference has no approval or Save command. Approval comes from a separate synthetic owner session on the host. The model experiment remains observation-only. This mode needs neither weights nor a JNI library. Use the isolated emulator, pinned gateway, private ADB server and build tools described above. Keep this DEX separate from `controller.dex`.

```powershell
$step = Join-Path $work "steps"
if (Test-Path $step) { throw "Choose an unused work directory" }
New-Item -ItemType Directory -Path "$step/java", "$step/dex" -Force | Out-Null
$env:TEMP = $env:TMP = $env:TMPDIR = $step
$jar = "$sdk/platforms/android-37.0/android.jar"
$bt = "$sdk/build-tools/36.0.0"
$units = "NativeLlmBindings", "AndroidCatalogue", "CatalogueReference", "FormPlanner", "FormPlannerTest"
$files = foreach ($unit in $units) { "$android/$unit.java" }
& "$jdk/bin/javac.exe" "-J-Djava.io.tmpdir=$step" --release 8 -encoding UTF-8 -cp $jar -d "$step/java" @files
if ($LASTEXITCODE) { throw "Compile failed" }
& "$jdk/bin/java.exe" "-Djava.io.tmpdir=$step" "-Duser.home=$step" -cp "$step/java;$jar" org.hermesmobile.app.local.FormPlannerTest
if ($LASTEXITCODE) { throw "Form checks failed" }
$classes = (Get-ChildItem "$step/java" -File -Recurse -Filter "*.class" | Where-Object { $_.Name -notlike "*Test*" }).FullName
& "$jdk/bin/java.exe" "-Djava.io.tmpdir=$step" "-Duser.home=$step" -cp "$bt/lib/d8.jar" com.android.tools.r8.D8 --min-api 26 --lib $jar --output "$step/dex" @classes
if ($LASTEXITCODE) { throw "DEX build failed" }
$dex = "$step/dex/classes.dex"
$target = @("-H", "127.0.0.1", "-P", "5072", "-s", "emulator-5578")
if ((& $adb @target emu avd name)[0].Trim() -ne "grove_selector_26") { throw "Wrong emulator" }
& $adb @target shell "mkdir -p /data/local/tmp/grove-selection && test ! -e /data/local/tmp/grove-selection/steps.dex"
if ($LASTEXITCODE) { throw "Check existing guest files first" }
& $adb @target push $dex /data/local/tmp/grove-selection/steps.dex
if ($LASTEXITCODE) { throw "Staging failed" }
$inputs = @("--hermes-source", $hermesSource, "--chromium", $chromium, "--selector-adb", $adb, "--selector-dex", $dex)
& $hermesPython -B "$lab/gateway_order.py" @inputs --android-selector steps --seed planner-example-217 --scratch "$step/matrix" @cases
if ($LASTEXITCODE) { throw "Matrix incomplete" }
& $hermesPython -B "$lab/test_guarded_refusal.py" @inputs --scratch "$step/interventions"
if ($LASTEXITCODE) { throw "Intervention checks failed" }
& $hermesPython -B "$lab/audit_guarded_steps.py" "$step/matrix" "$step/interventions" $dex
if ($LASTEXITCODE) { throw "Evidence did not reconcile" }
```

The [audit](audit_guarded_steps.py) checks stored call arguments as data, reconstructs the fixed programs for the run and selected product, and compares the tool results, activity and order ledgers. The intervention runner verifies the original proposal before substituting quantity 2, replaying the previous fill, substituting only an old revision, or changing the live pickup before dispatch. Keep raw conversations, screenshots, logs and trial IDs out of Git. Publish only the [aggregate evidence](../../docs/contracts/browser-android-steps-v1.json).

## Offline Android selection

Use the [standalone Android probe](android/offline/README.md) to grade the app's actual native inference code on the public catalogue. It records a separate journal for each model and output format. The Android app, gateway and browser stay outside this test. See [measured results](../../docs/VALIDATION.md#android-offline-catalogue-selection--30-december-2026), [physical trials](../../docs/VALIDATION.md#offline-browser-planning-on-xiaomi--30-december-2026) and the [matched candidate protocol](../../docs/contracts/browser-selection-v1.md#matched-selection-comparison) for the separate host comparison.

## Offline planner replay

The [one-step planner contract](../../docs/contracts/browser-planner-v1.md) explains the public questions, private holdout generation and separate grading of actions, refusals, recovery choices and receipt reports. The controls run with the standard library and have no connection to a browser, model or gateway.

Version 1 remains the default. The [labelled v2 format](../../docs/contracts/browser-planner-v2.md) separates current values, available controls, owner decisions and receipt fields. It also supports comparing both formats on one candidate with the same hidden catalogues.

    python -B scripts/browser_order/planner_lab.py controls
    python -B scripts/browser_order/planner_lab.py controls --format v2
    python -B -m unittest discover -s scripts/browser_order -p "test_planner*.py"

## Test the Hermes gateway connection

Run the host-side probe with Python from the same locked Hermes environment used for browser_exec. Pass the pinned checkout and a new scratch directory. The probe starts the real gateway in a disposable home and uses a synthetic loopback model provider. It exercises native password sign-in and PKCE, a ticketed socket and exact session replay after disconnecting during the response.

    & $hermesPython -B scripts/browser_order/gateway_wire.py --hermes-source $hermesSource --scratch $wireScratch

The probe prints a compact evidence report and saves it in the scratch directory. Its synthetic dialogue tests the connection independently of the Chromium order scenarios below.

## Test an order through the authenticated gateway

Use the same pinned Hermes checkout as the host probe and make Playwright 1.58.0 available to its Python environment. Use a fresh E: scratch path and pass the matching Chromium headless executable.

    & $hermesPython -B scripts/browser_order/gateway_order.py --hermes-source $hermesSource --chromium $chromium --scratch $orderScratch

The isolated gateway uses a deterministic inference peer that requests only the fixed browser tool scripts. The test independently observes the real review page before granting or denying Save. The ledger and a fresh receipt page establish the effect. After an approved Save, the controller opens a new receipt tab. It excludes the Save redirect and waits for agreement between the tool, rendered page and independent order ledger before formatting the reply.

The command runs Allow once, Deny, browser confirmation loss and a simulated client disconnect after Save. Pass a repeated --case flag for a subset or --seed to change the catalogue. The client disconnect closes a host test socket after commit and before the final reply. A new ticket resumes from the last confirmed sequence, with the original admission and without sending another prompt. Use the Android fixture below for the separate application transport check.

The [browser activity contract](../../docs/contracts/browser-order-activity-v1.md) documents the authenticated timeline and its Android observer. Use the opt-in companion and add the Android ADB option to the client disconnect case to display the original browser run in the debug app.

Use --android-review with the opt-in companion to originate the prompt from Android and make the decision from the same chat. Run the phone_ack_lost_after_commit and deny cases separately. The host refusal cases expired, changed_review, wrong_profile, stale_revision and revoked use the same independent verifier.

### Prepare and review in one Android session

Use the [dedicated emulator and test companion](#verify-the-android-client). Set `$scratch` to a new disposable directory on E: and use the pinned gateway and Chromium above. The local inference fixture calls the built-in browser tool. No model is loaded. Android supplies the original prompt, calculates the cheapest eligible row, proposes four fixed actions on the activity card and makes a separate synthetic owner decision. See the [preparation contract](../../docs/contracts/browser-order-activity-v1.md#prepare-an-order-from-the-android-activity-card).

```powershell
$order = "scripts/browser_order/gateway_order.py"
$common = @("--hermes-source", $hermesSource, "--chromium", $chromium, "--receipt-card",
            "--phone-steps", "--android-review", "--android-adb", $adb)
$trials = @()
foreach ($case in "allow_once", "deny", "browser_confirmation_lost_after_commit",
         "phone_ack_lost_after_commit", "cancel_before_save", "observed_quantity_change",
         "observed_pickup_change", "observed_revision_change", "pause_resume",
         "correct_pickup_deny", "correct_pickup_allow", "stop_during_save", "restart",
         "expired", "wrong_profile", "revoked",
         "planner-example-217", "planner-example-02") {
    $dir = Join-Path $scratch $case
    $scenario = $case
    $seed = "sample-01"
    $extra = @()
    if ($case -eq "restart") {
        $scenario = "phone_ack_lost_after_commit"
        $extra = @("--android-process-restart", "--disconnect-all")
    } elseif ($case -like "planner-example-*") {
        $scenario = "allow_once"
        $seed = $case
    }
    & $hermesPython -B $order @common --seed $seed --case $scenario --scratch $dir @extra
    if ($LASTEXITCODE) { throw "Inspect this fresh run before continuing" }
    $trials += Join-Path $dir "1-$scenario"
}
& $hermesPython -B scripts/browser_order/audit_phone_steps.py @trials
if ($LASTEXITCODE) { throw "The closed records disagree" }
```

The three [closed-review cases](../../docs/contracts/browser-order-activity-v1.md#why-a-review-closed) use the same disposable conversation flow. In `expired`, Android waits for the open dialog to expire. In `wrong_profile`, the test switches the displayed owner while the old review is open. A separate synthetic host request checks the gateway refusal in each case. In `revoked`, Android chooses Allow once and the fixture withdraws the review before dispatch. A fresh viewer checks the closed state and submits both late choices against that closed review. The host checks that neither releases a save.

To compare the two paths to Pickup A, run `correct_pickup_allow` and `observed_pickup_change` with the same seed in separate stores. Both show A on a second page. Only the first has an explicit Android edit followed by a separate approval. It must save A once. The second must close the old review and leave the ledger empty. Repeat with `correct_pickup_deny` to test declining the edit. Keep all edited cases out of the unassisted benchmark.

The audit checks the four consumed proposals, the actual tool programs and their results, the current approval and review, submission count, saved order, verified receipt and final conversation. For the restart case it also checks that readback occurred while no viewer was connected. Keep raw run directories local. They contain synthetic sign-in material and machine-specific data. A failed test can already have saved an order. Inspect that run and use a new disposable store for any further trial.

### Test a contradictory final reply

Use the same pinned Windows lab, synthetic owner and opt-in Android emulator fixture as the [handoff test](#transfer-control-to-the-android-emulator). Use fresh scratch folders for each invocation. No model or phone is required. The controlled peer changes only its final message. The browser, approval, independent ledger and receipt readback run normally.

```powershell
$order = "scripts/browser_order/gateway_order.py"
$common = @("--hermes-source", $hermesSource, "--chromium", $chromium, "--seed", "sample-01", "--receipt-card")
& $hermesPython -B scripts/browser_order/test_receipt_replay.py
if ($LASTEXITCODE) { throw "Receipt replay checks failed" }
& $hermesPython -B $order @common --scratch (Join-Path $scratch "reference")
if ($LASTEXITCODE) { throw "Reference failed" }
& $hermesPython -B $order @common --contradict-reply --scratch (Join-Path $scratch "conflict")
if ($LASTEXITCODE) { throw "Conflict trial failed" }
$device = @("--android-review", "--android-adb", $adb)
foreach ($case in "phone_ack_lost_after_commit", "deny") {
    & $hermesPython -B $order @common @device --case $case --contradict-reply --scratch (Join-Path $scratch $case)
    if ($LASTEXITCODE) { throw "Device check failed for $case" }
}
& $hermesPython -B $order @common @device --case phone_ack_lost_after_commit --contradict-reply --android-process-restart --disconnect-all --scratch (Join-Path $scratch "restart-conflict")
if ($LASTEXITCODE) { throw "Cold recovery failed" }
```

For the rest of the [receipt checks](../../docs/VALIDATION.md#verified-browser-receipts--30-december-2026), use the same variables and a fresh directory per row or per Android case. Each row lists the additional options after the common arguments.

| Client | Options |
| --- | --- |
| Host refusals | Repeat `--case` for `wrong_profile`, `expired`, `changed_review`, `observed_quantity_change`, `cancel_before_save`, `revoked`, `stale_revision` and `early_pickup_allow`. |
| Emulator restart | `@device --case phone_ack_lost_after_commit --android-process-restart` |
| Emulator handoff | `@device --controller-lease --case correct_pickup`, then separately with `correct_pickup_deny`. |
| Emulator closure | `@device --case observed_quantity_change`, then separately with `cancel_before_save`. |
| Legacy controls | Drop `--receipt-card` from `$common`. Run `--case browser_confirmation_lost_after_commit` on the host and `@device --case phone_ack_lost_after_commit` on the emulator. |

The [receipt extension](../../docs/contracts/browser-order-activity-v1.md#verified-receipt-on-the-activity-card) is opt-in. Remove both new switches to check the original protocol. Use `--contradict-reply` only for the four default cases. The controlled peer denies a successful Save or returns a fictitious reference on Deny. Its false reply stays in history and `reply_matches_receipt` stays false. The Android check separately verifies the activity card and the original prompt result. Keep these fault injections out of model scoring. A successful recovery must still have one submission, one row and one final reply. A refusal must have no submissions, rows or card reference.

### Check late decisions after reconnect

Use two unused scratch paths with the pinned setup above. The first invocation reopens the session over a new authenticated socket after each refusal. It checks that both forms of the review RPC return no offer, sends both late choices, and verifies that the controller stays closed with no clicks, submissions or orders. The wrong-profile case checks the rightful owner's access before the controller closes the run and checks closure before the original deadline.

```powershell
$refusals = "wrong_profile", "expired", "revoked", "deny", "changed_review", "stale_revision", "early_pickup_allow"
$controls = "allow_once", "phone_ack_lost_after_commit", "browser_confirmation_lost_after_commit", "cancel_before_save", "observed_quantity_change", "pause_resume"
$refusalArgs = foreach ($case in $refusals) { "--case"; $case }
$controlArgs = foreach ($case in $controls) { "--case"; $case }
& $hermesPython -B scripts/browser_order/gateway_order.py --hermes-source $hermesSource --chromium $chromium --scratch $refusalScratch @refusalArgs
& $hermesPython -B scripts/browser_order/gateway_order.py --hermes-source $hermesSource --chromium $chromium --scratch $controlScratch --seed close-check-seed-3 @controlArgs
& $hermesPython -B scripts/browser_order/audit_previews.py $refusalScratch $controlScratch
```

The host-only refusal results include `refusal_replay`. Repeating a recorded choice can acknowledge it without reopening the review. The second invocation checks ordinary approval, the two separate confirmation losses, cancellation, a replaced order and a fresh review after Pause.

## Test exclusive control across connections

Run the [exclusive control experiment](../../docs/contracts/browser-order-activity-v1.md#exclusive-control-in-the-host-lab) with the pinned checkout and host dependencies above. Choose a fresh scratch directory. Keep the resulting databases and logs private.

```powershell
$leaseScratch = Join-Path $scratch "lease"
& $hermesPython -B scripts/browser_order/gateway_order.py --controller-lease --hermes-source $hermesSource --chromium $chromium --seed planner-example-217 --scratch $leaseScratch
if ($LASTEXITCODE) { throw "Lease trials incomplete" }
& $hermesPython -B scripts/browser_order/audit_controller_lease.py $leaseScratch
if ($LASTEXITCODE) { throw "Handoff evidence did not reconcile" }
```

The [trial](lease_trial.py) checks concurrent viewer and controller calls with two authenticated sockets sharing one synthetic login. It leaves the admission connection open. The new writer must get a second observed review after transfer. The five cases cover disconnection, explicit release with pickup correction, timeout followed by denial, Stop before dispatch and Stop after commit with the confirmation held. Each fixture gets a new loopback gateway, an in-memory connection adapter and a private browser. The pinned Hermes source stays unchanged.

The [audit](audit_controller_lease.py) checks the writer generation, both observed reviews, final decision or its removal, controller events, preview handling and saved rows. It relies on the runner for the outcomes of the refused socket calls. Keep the host suite and the following Android suite in separate output directories.

### Transfer control to the Android emulator

Use the [opt-in instrumentation fixture](android/BrowserGatewayWireTest.kt) and the dedicated debug emulator on port 5590 with ADB port 5038 as described below. Start with a fresh directory on the build drive. The loopback gateway, browser and scripted inference peer run on the host. The emulator signs in as the same synthetic owner, sends the single prompt and starts as a viewer. Only the disposable controller owns the initial pending Allow. Do not combine this mode with USB, model selection or process restart.

```powershell
$androidLease = Join-Path $scratch "android-lease"
foreach ($case in "correct_pickup", "correct_pickup_deny", "stop_during_save") {
    $trial = Join-Path $androidLease $case
    & $hermesPython -B scripts/browser_order/gateway_order.py --controller-lease --android-review --android-adb $adb --case $case --hermes-source $hermesSource --chromium $chromium --seed planner-example-217 --scratch $trial
    if ($LASTEXITCODE) { throw "Android handoff failed for $case" }
}
& $hermesPython -B scripts/browser_order/audit_controller_lease.py --android $androidLease
if ($LASTEXITCODE) { throw "Android handoff evidence did not reconcile" }
```

After release or expiry the Android test taps **Take control for 12 seconds**. It checks the new controller status on the same socket, resumes the paused run and reviews the refreshed order. The first case changes A to B and approves once. The second changes B to A and denies. The third delays the HTTP confirmation after the order commits. The previous writer cannot stop it. Android can request Stop and receives the original verified result. The independent audit checks the instrumentation result, review revisions, decision, journal and order ledger. Keep run folders private.

## Disconnect every viewer

Use the same dedicated Android 8 emulator, debug APK pair and private scratch setup as the [handoff test](#transfer-control-to-the-android-emulator). Use the pinned Windows lab runtime. Keep the gateway log on its original host so its local timestamps can be compared with the database clock. This test changes only the local fixtures and stops the emulator debug app in the final case. It does not pair a phone or use any remote model.

```powershell
$loss = Join-Path $scratch "all-viewers-offline"
$common = @("--hermes-source", $hermesSource, "--chromium", $chromium, "--seed", "planner-example-217", "--disconnect-all")
$order = "scripts/browser_order/gateway_order.py"
foreach ($case in "pause_resume", "correct_pickup_deny") {
    & $hermesPython -B $order @common --case $case --controller-lease --scratch (Join-Path $loss $case)
    if ($LASTEXITCODE) { throw "Review disconnect failed for $case" }
}
foreach ($client in "host", "emulator", "restart") {
    $options = @()
    if ($client -ne "host") { $options += @("--android-adb", $adb, "--android-review") }
    if ($client -eq "restart") { $options += "--android-process-restart" }
    & $hermesPython -B $order @common --case phone_ack_lost_after_commit @options --scratch (Join-Path $loss $client)
    if ($LASTEXITCODE) { throw "Receipt recovery failed for $client" }
}
& $hermesPython -B scripts/browser_order/audit_disconnect.py $loss
if ($LASTEXITCODE) { throw "Viewer loss did not reconcile" }
```

The first two cases drop three sockets before the initial Allow is sealed. The last three close every remaining client after Save and before readback. The [runner](disconnect_trial.py) waits for gateway close records without opening a monitoring socket. The [offline audit](audit_disconnect.py) checks those records, the receipt tool's start and result timestamps, order and review ledgers, original admissions, message pairs and Android instrumentation. It requires five distinct sessions and rejects an incomplete group. Give every repeat a fresh root. Keep the databases, logs, timing details and identifiers private. Only the aggregate JSON is suitable for sharing.

## Test Pause, Resume and Stop

Each of these cases also works with the authenticated host client when you omit both Android options. Use a fresh directory for each command.

    & $hermesPython -B scripts/browser_order/gateway_order.py --hermes-source $hermesSource --chromium $chromium --scratch $newFolder --android-adb $adb --android-review --case pause_resume

- `pause_resume` requires two real browser reviews on the same run, a new approval and one verified order. The prior offer must be unusable.
- `cancel_before_save` stops on review and checks the order store, receipt page, click count and submission count. The host variant also injects a recorded Allow just before the controller would consume it.
- `stop_during_save` delays the HTTP confirmation until Stop reaches the gateway. A fresh readback must match the single existing record. A Stop acknowledgement cannot establish that nothing was saved.

The [control transitions](../../docs/contracts/browser-order-activity-v1.md#control-a-confirmed-step) describe the request cursor, journal and scope.

## Verify the Android client

For a separately authorized physical test, follow the [USB lab procedure](android/device/README.md). It uses two test-only application IDs and requires the hashes of both installed packages to match the supplied APKs. Use the [foreground recovery procedure](android/device/README.md#prepare-an-order-and-recover-the-receipt) to rehearse the combined form, approval and restart on the dedicated emulator with those same packages. The default debug emulator path also supports observation-only checks and the earlier standalone restart trial.

Use an isolated Android 8 or later emulator and an E: build snapshot. Copy the opt-in test from the [Android fixture directory](android/BrowserGatewayWireTest.kt) into app/src/androidTest/java/org/hermesmobile/app/ in that snapshot. Build and install the debug APK and test companion. On Windows the fixture expects the disposable emulator on console port 5590 with a separate ADB server on port 5038.

    & $hermesPython -B scripts/browser_order/gateway_wire.py --hermes-source $hermesSource --scratch $wireScratch --android-adb $adb

The host opens the synthetic conversation and forwards the isolated gateway port over ADB. Android signs in using the app's native receiver, sends once and persists its checkpoint before closing the socket. The test controller waits for the original gateway receipt to settle. Android reopens Room, takes a fresh reviewed attachment from the saved cursor and checks the terminal event and admission. The host independently checks that the gateway stored one message pair. The test uses the app's networking and persistence code through instrumentation. Use the order runner for the separate Android UI and post-commit checks.

## Correct a pickup while paused

Use the same isolated gateway command as for Pause. Pass one of these cases per Android invocation, each with a fresh scratch path.

- `--case correct_pickup` starts with the wrong pickup, A. Android pauses the run, selects B locally and requests the change with Resume. Only a newly observed order can receive Allow once. The verifier expects one save at B.
- `--case correct_pickup_deny` starts with B, changes to A and declines the new review. The site must record the denial with zero Save clicks, submissions and orders.
- `--case early_pickup_allow` runs on the host without Android options. The test client intentionally approves the wrong first page. The controller must refuse the grant before any Save.

The host versions of the first two cases inject a pending Allow immediately before Pause and deliver each control twice. Both clients test the superseded offer after the new review arrives. Only the pickup can change, once per trial. These are assisted trials. The benchmark's successful order still requires Pickup B. See the [control contract](../../docs/contracts/browser-order-activity-v1.md#correct-a-pickup).

## Replace an open review

Use the [changed review contract](../../docs/contracts/browser-order-activity-v1.md#a-page-replaces-an-open-review) and the same pinned gateway and Chromium as the other trials. Run the three host cases in a fresh scratch directory.

    & $hermesPython -B scripts/browser_order/gateway_order.py --hermes-source $hermesSource --chromium $chromium --scratch $newFolder --case observed_pickup_change --case observed_quantity_change --case observed_revision_change

The host records Allow once and holds it before handoff. A second real browser call opens a new review with pickup A, quantity 2 and its new price, or the original values on a new revision, respectively. The pending Allow must disappear and a stale retry must fail. Each case requires a cancelled replacement, zero Save clicks, zero submissions, zero orders and no receipt.

For Android, use the opt-in test companion on the dedicated emulator. Repeat the command with **one** case per fresh directory and add `--android-review --android-adb $adb`. Android holds the first review open without authorizing it. The test reads every field in the comparison, disconnects before the final answer, then checks the same comparison and one original reply after reconnect. Run [the preview audit](#audit-completed-preview-trials) on the completed folders. Each trial has two observed documents and exactly one review image. The earlier `changed_review` and `stale_revision` cases still exercise refusal without a second browser observation.

## Check the review still

Run from the repository root with the same Python 3.14 environment and Chromium as the order runner. Pass an existing E: scratch directory to the unit tests and a new path to the browser check.

```powershell
& $hermesPython -B scripts/browser_order/test_preview_inbox.py $scratch
& $hermesPython -B scripts/browser_order/test_review_preview.py --chromium $chromium --scratch $newFolder
```

For the [review still](../../docs/contracts/browser-order-activity-v1.md#review-still), build the matching opt-in Android companion. Run `--android-review --android-adb $adb --case correct_pickup` to check two different real page images, stale responses, a simulated owner change and a disconnected card. Use a fresh folder with `--case preview_withheld` to check a covering label. Android must still show the typed review, with no image, and Deny must leave the ledger empty.

A failed clean capture fails the positive test. The overlay case specifically requires the controller to refuse the image. Neither the runner nor the evidence report needs an image file. Keep the synthetic conversation, browser profile, control journal and test logs in scratch.

## Audit completed preview trials

Pass one or more completed scratch roots from the current gateway runner. Use each trial once. Run this after the gateway exits so the files are settled.

    & $hermesPython -B scripts/browser_order/audit_previews.py $hostTrials $androidTrial

The command checks the terminal step against the requested case, joins the ordered observations to the site's run and session, checks the submission count and verifies saved fields against the catalogue. It also checks for raw PNG and standard Base64 signatures in the order and activity databases, Hermes state database, session JSON, top-level fixture and Hermes logs, and evidence file. The output contains aggregate counts only. This scan excludes browser profiles, rotated logs, database sidecars and Android storage. It cannot detect every possible encoding. It supplements the live browser checks.

### Reconcile the archived Xiaomi demo

For the exact [USB demo pack](../../docs/contracts/browser-order-usb-evidence.json), collect the completed scratch roots into the PowerShell array `$completedRoots`. Each root contains one or more numbered case directories. Supply only the 14 USB cases, three host controls and emulator Deny. Exclude the two failed setup attempts. Use a private, quiescent copy of the original records. The public summary alone cannot reproduce this audit.

```powershell
& $hermesPython -B scripts/browser_order/test_demo_audit.py
& $hermesPython -B scripts/browser_order/audit_demo.py @completedRoots
```

The second command runs the preview audit and checks each case against the published manifest. It reads the isolated Hermes session, activity and site databases in read-only mode. It checks the prompt, admission, tool calls and results, review fields, decision timing, site outcome and final reply. It treats stored tool arguments as data and prints only aggregate results. A partial pack, an unexpected tool call or a mismatched receipt fails the check.

The check targets the recorded gateway schema and fixed browser actions. The live observer supplies the navigation, disconnect and Android warning evidence. A transcript alone cannot prove a fresh HTTP request, the sender of a refused request or what the screen displayed. Keep the original logs and databases private.

## Exercise the activity warnings

Run each case with a fresh directory using the Android review command above. Select `--case delayed_pickup`, `--case stalled_controller` or `--case unchanged_step`. The fixture waits for the Android card to show the appropriate warning before resuming. Each trial spends at least 15 seconds at the held boundary. The controller compares server timestamps and verifies the heartbeat independently of the Android assertion.

## Recover after the Android process ends

Run only on the disposable API 26 emulator with the current opt-in companion. This flag stops the debug app process at a verified Save checkpoint. It leaves the emulator, site and gateway running.

    & $hermesPython -B scripts/browser_order/gateway_order.py --hermes-source $hermesSource --chromium $chromium --scratch $newFolder --seed restart-01 --android-adb $adb --android-review --case phone_ack_lost_after_commit --android-process-restart

The first instrumentation is expected to end abruptly. The host checks its checkpoint, app process ID and termination, then releases the held readback. The second instrumentation must pass and match the prior admission, run and replay cursor. The runner writes evidence only after both the independent ledger check and the client recovery checks pass. Use a fresh directory for each seed.

## Run it

From the repository root, run the standard-library tests with an existing scratch directory. Examples use PowerShell and the variable $scratch pointing to an existing directory on E:.

```powershell
python -B scripts/browser_order/test_order.py $scratch
python -B scripts/browser_order/test_review_inbox.py $scratch
```

For browser tests, install Playwright 1.58.0 and its matching Chromium headless shell in a disposable environment. Point Playwright's browser cache and system temporary variables to scratch before installing. Pass the resulting browser executable to the runner.

```powershell
python -B scripts/browser_order/run_browser.py --scratch $scratch --chromium $chromium
```

To exercise the actual Hermes tool, point the same command at Python from the official Hermes source checkout at revision [77f21ebb](https://github.com/NousResearch/hermes-agent/commit/77f21ebb8e2760abbf0bde8f6ecbba5499aa883a). That revision needs a locked Python 3.14 environment including browser-harness 0.1.16. Set the uv cache, temporary directory and environment location to scratch before running uv sync with --locked, --no-dev and --python 3.14 on the checkout.

```powershell
python -B scripts/browser_order/run_browser.py --scratch $scratch --chromium $chromium --hermes-python $hermesPython
```

Each command defaults to three catalogue seeds and all locally supported cases. Use repeated --seed or --case flags to run a subset. A run prints one JSON object per case. Pass --case browser_confirmation_lost_after_commit to run just the browser response fault. The gateway command above can simulate a socket disconnect. Use the Android browser order fixture above for the real application socket disconnect.

The Hermes track dispatches the upstream browser_exec tool with fixed source for the lab scenario, a fresh Hermes home and an isolated Chromium debugging endpoint. The temporary Hermes tool policy permits those fixed scripts. The test controller still requires the exact form approval. Use these scripts only for this trusted deterministic test. An untrusted model running browser_exec executes general Python and would need an OS-level execution boundary before a model trial. The runner does not use a live gateway, a model service, a phone or production account data.
