# Android foreground browser lab

Use the [dedicated emulator](#prepare-an-order-and-recover-the-receipt) or an authorized, unlocked ARM64 USB test phone. The lab opens a foreground window, exercises the app's review card and closes the test package. Reserve the phone for the duration of the trial. The gateway runs in the host's disposable Hermes home with a synthetic account, fixed inference peer and local Chromium. Never point this runner at an existing account or live gateway.

## Build a separate pair

Start from a clean source snapshot. Use the same verified Android SDK, Gradle cache and Java environment as the Android debug build. On Windows choose a fresh scratch directory on E: and direct temporary files, Android user state and the project cache there. Use an existing **lab debug key** or a new lab build home. Do not supply release signing variables. The script creates a new project outside the checkout and refuses to overwrite it.

```powershell
$lab = (Resolve-Path scripts/browser_order).Path
$env:TEMP = $env:TMP = $env:TMPDIR = $scratch
$env:ANDROID_USER_HOME = "$scratch/android-user"
$env:SIGNAL_GROVE_BUILD_ROOT = "$scratch/output"
$env:HERMES_BUILD_HOME = "$scratch/lab-key"
$project = "$scratch/project"
& $hermesPython -B "$lab/prepare_android_lab.py" $project
if ($LASTEXITCODE) { throw "Lab staging failed" }
Push-Location -LiteralPath $project
try {
    .\gradlew.bat --offline --no-daemon --project-cache-dir "$scratch/gradle-project" assembleDebug assembleDebugAndroidTest
    if ($LASTEXITCODE) { throw "Lab build failed" }
} finally { Pop-Location }
$app = "$scratch/output/app/outputs/apk/debug/app-debug.apk"
$tests = "$scratch/output/app/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
```

The project copies the standard Kotlin sources, resources and the single opt-in wire test. It uses the app's pinned dependencies and debug key preparation. It omits the production application startup, launcher, native model binaries, profile storage, boot receivers, background services and unrelated test providers. Release variants are disabled. Each test uses a new synthetic identity and disposable database.

## Verify before installation

Use the SDK's `apksigner` and `apkanalyzer` from the configured Android toolchain. Both APK signatures must verify and match the expected lab signer. Inspect the manifest files from the exact APKs.

```powershell
& $apksigner verify --print-certs $app
& $apksigner verify --print-certs $tests
& $apkanalyzer manifest print $app | Set-Content -Encoding utf8 "$scratch/app.xml"
& $apkanalyzer manifest print $tests | Set-Content -Encoding utf8 "$scratch/tests.xml"
& $hermesPython -B "$lab/check_android_lab.py" "$scratch/app.xml" "$scratch/tests.xml"
Get-FileHash -Algorithm SHA256 $app,$tests
& $adb -P 5037 -d shell pm list packages -u org.hermesmobile.app.browserlab
```

Stop if any check fails, the developer tools report more than one USB phone, the signer is unexpected or the package IDs are in use. Use a fresh install. Only the lab ID and its test companion should appear afterward.

```powershell
& $adb -P 5037 -d install-multi-package -t $app $tests
```

The test window requires a caller holding the platform's `android.permission.DUMP` permission. Neither package requests that permission. The authenticated ADB shell can open the window explicitly. Do not grant new permissions or weaken device security for this test. Leave the normal apps closed or in the background. An Android installation or authentication prompt is for the owner to resolve.

## Run and audit

Use the [pinned host setup and order cases](../../README.md#test-an-order-through-the-authenticated-gateway). Start with `deny`. Run exactly one case per new folder. Keep all package paths, device identifiers, activity logs and raw gateway records in local scratch.

```powershell
& $hermesPython -B "$lab/gateway_order.py" --hermes-source $hermesSource --chromium $chromium --scratch $newFolder --android-review --android-adb $adb --usb-lab-apks $app $tests --case deny
if ($LASTEXITCODE) { throw "Inspect the existing trial before any new action" }
& $hermesPython -B "$lab/audit_previews.py" $newFolder
```

The explicit USB option selects the dedicated pair on one physical device. The runner verifies both installed base APK hashes, a single matching test runner and the selected USB transport. A stale, split or mismatched package stops the trial. The normal debug and Messenger apps are never selected. Without the option, Android review continues to target the dedicated emulator. For the combined form and process restart, use the steps below. Model selection has a separate fixture.

ADB forwards only the disposable gateway's loopback port, refuses to replace an existing rule and removes the matching mapping at exit. The phone's test client resolves the synthetic web origin locally. A host command opens the test window once the test harness is ready. It waits for Android's resumed activity before displaying the Compose card. The test uses ordinary Compose actions on the card and observes the same session after reconnect. The host stops only the isolated lab process on exit. A timeout or missing terminal result requires inspection of the original admission, submission log and order ledger. Never replay an uncertain save.

After testing, verify no lab mapping remains, compare existing app identities and remove only the two temporary packages created in this procedure after confirming their installed hashes. Keep user apps and data intact. This lab does not pair the phone with a real account, test a production upgrade, enable background operation or authorize arbitrary sites.

## Prepare an order and recover the receipt

For the combined Android session, use the same verified APK files on either target. Run the emulator rehearsal first. Start the dedicated `sg_browser_gateway_api26` emulator on port 5590 using its private ADB server on port 5038. For the emulator, replace the USB package query and install command above with this sequence. Keep the signature and manifest checks.

```powershell
$target = @("-P", "5038", "-s", "emulator-5590")
$name = & $adb @target emu avd name
if ($LASTEXITCODE -or @($name)[0] -ne "sg_browser_gateway_api26") { throw "Wrong lab emulator" }
$existing = & $adb @target shell pm list packages -u org.hermesmobile.app.browserlab
if ($LASTEXITCODE -or $existing) { throw "Lab package check failed or IDs in use" }
foreach ($file in $app, $tests) {
    & $adb @target install -t $file
    if ($LASTEXITCODE) { throw "Stop and inspect the installed packages" }
}
```

For a physical trial use the USB installation procedure above on one authorized, unlocked ARM64 phone. Set `$transport` to `"--usb-lab-apks"` for both commands below. The USB runner selects port 5037. The APKs contain no launcher and the host opens the test window. Never use a saved account or production app for these tests.

Choose a fresh `$newFolder` for every invocation and run one case at a time. Start with denial, inspect the audit, then choose `phone_ack_lost_after_commit` for cold recovery. The remaining cases in the [published rehearsal](../../../../docs/contracts/browser-foreground-recovery-v1.json) are `expired`, `wrong_profile`, `revoked`, `correct_pickup_deny`, `browser_confirmation_lost_after_commit` and `cancel_before_save`.

```powershell
$transport = "--emulator-lab-apks"
$case = "deny"
$pair = @($transport, $app, $tests)
$extra = @()
if ($case -eq "phone_ack_lost_after_commit") {
    $extra = @("--android-process-restart", "--disconnect-all")
}
$flags = @("--hermes-source", $hermesSource, "--chromium", $chromium,
           "--scratch", $newFolder, "--seed", "sample-01", "--case", $case,
           "--android-adb", $adb, "--android-review", "--receipt-card", "--phone-steps")
& $hermesPython -B "$lab/gateway_order.py" @flags @pair @extra
if ($LASTEXITCODE) { throw "Inspect the trial and ledger before any further action" }
$trialFolder = Join-Path $newFolder "1-$case"
& $hermesPython -B "$lab/audit_phone_steps.py" @pair $trialFolder
if ($LASTEXITCODE) { throw "Preserve the original evidence and inspect the discrepancy" }
```

For the [edited pickup comparison](../../../../docs/contracts/browser-edited-pickup-v1.json), keep the paired commands and use a fresh folder for each of `correct_pickup_deny`, `correct_pickup_allow`, `observed_pickup_change`, `observed_revision_change`, `observed_quantity_change`, `allow_once` and the cold recovery case. Then rerun `correct_pickup_allow` in three more fresh folders, replacing the sample seed with new private seeds. Choose catalogues with the cheapest eligible row at each position other than the sample's second row and cover both field orders. The raw audit includes seeds. Publish only aggregate results and the winning positions.

The restart trial deliberately stops the isolated Android process after commit. The first instrumentation log can end with a process error. Require the recovery test to pass, the original receipt to match and the independent audit to show exactly one order. Denial must show zero orders. To audit a batch, pass each numbered trial folder to one invocation with the same transport and APK pair. Keep USB and emulator results separate. Follow the cleanup checks above on the selected transport.
