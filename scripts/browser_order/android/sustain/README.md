# Foreground resource trial

This separate developer lab measures a fixed offline browser-planning workload on Android. It cannot browse, grant approvals, send prompts to a server or judge answer quality. It requests no permissions. Its only exported component is a launcher that ignores intent data and waits for a button press. The signed debug package is `org.hermesmobile.lab.sustain`. It uses its own files and a disposable signer. Never reuse a Signal Grove keystore or export this debug package as an update.

## Prepare the lab

Use an isolated lab host and a fresh scratch directory outside the checkout. Run the following in PowerShell from the repo root. Point `$sdk` and `$jdk` to Android SDK 37.0 with build tools 36.0.0 and a JDK with Java 8 target support. Use E: for Windows scratch, SDK state and emulator data. Use the previously verified portable static JNI builds from the [headless lab](../offline/README.md#build-the-probe). The builder accepts only the exact recorded API 26 x86_64 and ARM64 libraries and pinned public packet. Review any rebuild differences separately.

```powershell
$env:TEMP = $env:TMP = $env:TMPDIR = $scratch
$lab = "scripts/browser_order"
$work = "$scratch/foreground"
$packet = "$scratch/constrained.jsonl"
python -B "$lab/planner_constrained.py" export $packet
if ($LASTEXITCODE) { throw "Packet failed" }
python -B "$lab/android/sustain/build.py" $sdk $jdk $work $packet $x86Library $portableArmLibrary
if ($LASTEXITCODE) { throw "Build failed" }
```

Inspect the package name, version, signer and empty permissions list. Never install over an existing package. Keep weights out of the APK. On a **separately authorized** disposable test target, stage the previously verified [Qwen and LFM3 files](../../../../app/src/main/java/org/hermesmobile/app/local/CuratedPhoneModel.kt) in the lab package's private `files/qwen.gguf` and `files/lfm3.gguf` via binary-safe ADB `exec-in` and `run-as`. Verify size and SHA-256 on both sides. The activity checks the library and selected file again. The idle control loads neither. Never access another application's files.

Before timing anything, verify the journal and Stop paths on a dedicated, disconnected API 26 x86_64 ranchu emulator. The rehearsal is 90 seconds. Check the emulator name, ABI, OS level, Airplane mode, Wi-Fi, mobile data, virtual modem and absence of a default route before and after. The standalone safety tests can also run on the emulator. Copy `$work/dex/classes.dex` to a fresh guest scratch path, then use this command in its shell.

```sh
CLASSPATH=/data/local/tmp/grove-sustain-tests.dex app_process64 /system/bin org.hermesmobile.app.local.HealthTest
```

## Collect physical observations

1. Get separate approval for physical trials. Reserve the same phone for nine supervised 30-minute runs, plus setup and cooldown. Record its build, verified installation, original radio and private VPN state and reachability. Keep identifiers, raw journals and device logs private. Record ambient conditions, radio isolation and run order independently. A build fingerprint can be shared by many devices. No journal can prove the phone, operator or environment by itself.
2. Use manual brightness and keep the same screen configuration. Start each run at similar charge, room temperature and battery temperature. Keep the original battery, thermal and memory protections enabled. Disconnect power and USB before tapping Start. Verify radios are offline and keep monitoring them independently throughout. Record any uncertainty. Use a fresh lab process each time. Allow the phone to cool between runs.
3. Use the order below. Start one condition from the launcher. Leave it in the foreground and stay with the phone throughout. The screen remains awake only for the trial. Stop on any warning, instability or unexpected behavior. The trial stops for focus loss, leaving the foreground, multi-window, screen off, connecting power, a severe thermal report, battery temperature at or above 41 °C, battery below 20%, Android low memory or less than 512 MiB available. These are conservative lab cutoffs. The cold load check also requires the model-specific RAM floor. Missing power, brightness, temperature or thermal data disqualifies a physical run.

| Block | First | Second | Third |
| --- | --- | --- | --- |
| 1 | Idle | Qwen | LFM3 |
| 2 | Qwen | LFM3 | Idle |
| 3 | LFM3 | Idle | Qwen |

4. Each steady interval has 60 slots spaced 30 seconds apart. The first and last ten prompts match. The middle cycles through the public constrained catalogue. Every call uses a new context, four threads, a 4,096-token context, up to 1,024 input tokens and 128 sampled tokens. Allow 25 seconds per slot and at most one second of start delay. The worker and periodic monitor both check deadlines. Native cancellation is cooperative and can take longer. This measures **paced use**, with idle time between calls. The control uses the same screen, slot clock, status updates, health sampling and journal cadence.
5. After a terminal message, reconnect only to collect that run's private UUID-named JSONL file via `run-as`. Verify its digest. A missing finish, lost process, interruption or warning is a separate outcome. Preserve the partial record, never silently restart it or substitute a successful run. Record screen off, voluntary cancellation, process loss and returning to chat as separate observed cases. Restore and verify the original radio preferences, VPN state and private-host reachability.
6. Run the [journal checker](../../audit_android_sustain.py) with one file, or pass `--series` and all nine paths in order. It accepts successful trials with exit 0, returns 2 for recorded interruptions or invalid journals, and never awards series credit to a rehearsal. Match both the cold and post-load initial observations across runs within five percentage points, 2 °C, and the same thermal status, build and manual brightness. Independently verify the same phone, APK, radios, ambient conditions, order and all interruptions before drawing any battery conclusions.

## Interpret measurements

Take the baseline before loading, ready after the load, samples every three seconds, end at the steady deadline and disposed after closing the engine. The peak is the largest **sampled** process PSS. Shorter excursions can be missed. The report includes one-minute and first/last five-minute windows. Time to first nonblank answer and total latency both begin before prompt counting. Sampled tokens per second use the native decode timer, which excludes prefill and includes any end token draw. Empty or capped responses are counted separately. No answer bytes are logged or executed.

The checker reports charge used from ready to end only when all charge counter readings are available, nonincreasing and show a decrease. Within each block subtract the idle drain from each model drain. A missing comparison leaves the three-block median unknown. No battery inference is available from an emulator. The standalone lab does not measure the production app's UI or certify a model for browser control.
