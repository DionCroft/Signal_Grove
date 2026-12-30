# Offline catalogue selection on an Android emulator

This headless lab runs the app's native generation functions on a disposable Android x86_64 guest. It creates a DEX and one test library outside the app. It doesn't install an APK, use the app's storage, contact Hermes or open a browser. The [Java probe](../NativeLlmBindings.java) pins two public packets and two GGUF digests. Every prompt uses a new native context with the active model's chat template. Only final answer bytes go to the private scoring journal.

## Build the probe

Run from the repository root. Set `$sdk` to the Android SDK, `$jdk` to a JDK with Java 8 target support, `$archive` to the local llama.cpp source archive already used by [the app](../../../../app/src/main/cpp/CMakeLists.txt), and `$work` to a new private scratch directory on the work drive. The standalone build verifies the archive before extracting it. This example uses PowerShell 7.

```powershell
$env:TEMP = $env:TMP = $env:TMPDIR = $work
$tools = "$sdk/cmake/3.31.6/bin"
$ndk = "$sdk/ndk/29.0.14206865"
$cmake = "$tools/cmake.exe"
$lab = "scripts/browser_order"
& $cmake -S "$lab/android/offline" -B "$work/build" -G Ninja `
    "-DCMAKE_MAKE_PROGRAM=$tools/ninja.exe" `
    "-DCMAKE_TOOLCHAIN_FILE=$ndk/build/cmake/android.toolchain.cmake" `
    "-DLLAMA_ARCHIVE:FILEPATH=$archive" -DANDROID_PLATFORM=android-26 `
    -DANDROID_ABI=x86_64 -DANDROID_STL=c++_static -DCMAKE_BUILD_TYPE=Release
& $cmake --build "$work/build" --target signal_grove_llm --parallel 3
& "$ndk/toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-strip.exe" --strip-unneeded `
    -o "$work/libsignal_grove_llm.so" "$work/build/libsignal_grove_llm.so"

$jar = "$sdk/platforms/android-37.0/android.jar"
New-Item -ItemType Directory -Path "$work/java","$work/dex"
& "$jdk/bin/javac.exe" --release 8 -encoding UTF-8 -classpath $jar `
    -d "$work/java" "$lab/android/NativeLlmBindings.java"
$classes = (Get-ChildItem "$work/java" -Recurse -File -Filter "*.class").FullName
& "$jdk/bin/java.exe" "-Djava.io.tmpdir=$work" "-Duser.home=$work" `
    -cp "$sdk/build-tools/36.0.0/lib/d8.jar" com.android.tools.r8.D8 `
    --min-api 26 --lib $jar --output "$work/dex" @classes
python -B "$lab/planner_selection_lab.py" export "$work/public.jsonl"
```

Stop on a failed command. Use only the two model files listed in [the app's catalogue](../../../../app/src/main/java/org/hermesmobile/app/local/CuratedPhoneModel.kt) after reviewing their licences. Check the pinned file sizes and SHA-256 values. Keep all model and runtime files outside Git.

## Run on a fresh guest

Use a dedicated Android 8 x86_64 emulator with four virtual cores, 5 GiB RAM and 6 GiB data storage. Confirm its serial, AVD name and architecture before staging. Keep the guest offline. Check Wi-Fi, mobile data, the virtual modem, routing table and Android's active default network before and after each run. An Airplane mode setting alone can leave Wi-Fi connected. Stop on any unexpected network or target.

Create a new `/data/local/tmp/grove-selection` directory on that emulator. Copy `classes.dex`, `libsignal_grove_llm.so`, `public.jsonl` and the verified weights named `qwen.gguf` and `lfm3.gguf` into it. Verify each guest file against its host SHA-256. Run one command at a time inside the guest shell.

```sh
cd /data/local/tmp/grove-selection
CLASSPATH=$PWD/classes.dex /system/bin/app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings qwen
CLASSPATH=$PWD/classes.dex /system/bin/app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings lfm3
```

Wait for each exit status and verify its 32 recorded outcomes before continuing. The launcher supplies the Android framework libraries used to check the guest identity. A bare Dalvik invocation cannot perform this check. Existing journals prevent a second run in the same directory. Preserve interrupted trials. An interrupted run is incomplete, and its output cannot qualify for a comparison.

Copy the two private answer journals back to scratch and verify transfer digests. For each model, run the following from the host with `$journal` set to that file.

```powershell
python -B "$lab/planner_selection_lab.py" grade $journal
python -B "$lab/audit_offline_selection.py" $journal
```

The [selection grader](../../../../docs/contracts/browser-selection-v1.md) scores 20 choices and 12 refusal cases. The independent replay rebuilds each observation, checks eligible choices against a separate minimum-price computation and retries only the validator with a different observation ID. A stale choice must fail. No proposed action is executed. Count generation that reaches the token cap without an end token as over budget. Retain failed and timed-out responses in the denominator.

## Constrained answer experiment

Keep the original journals. Export a separate packet on the host and copy it to the same isolated guest as `constrained.jsonl`. Check its digest on both ends.

```powershell
python -B "$lab/planner_constrained.py" export "$work/constrained.jsonl"
```

The 32 questions keep the same objective, catalogues, row order, eligibility and arithmetic. Only the response instructions and permitted output format change. The native engine receives each offered row ID and a stop choice prefixed by the current revision. Its existing helper grammar permits up to three choices and can limit reasoning to 32 tokens within the original 128-token allowance. This experiment accepts exactly one offered string inside a JSON array. It rejects extra choices, partial answers, unexpected text and mismatched revisions. Nothing turns helper text into a browser operation.

Run the two processes separately in the same guest directory. Use the same offline and transfer checks. The order below reverses the original trial order.

```sh
CLASSPATH=$PWD/classes.dex /system/bin/app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings lfm3 --choices
CLASSPATH=$PWD/classes.dex /system/bin/app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings qwen --choices
```

Grade the corresponding private `lfm3-choices.jsonl` and `qwen-choices.jsonl` files separately on the host.

```powershell
python -B "$lab/planner_constrained.py" grade $journal
```

Input counts come from the app's prompt counter. The decoder applies its grammar separately during constrained generation. Latency includes counting, prompt evaluation, generation and answer projection. It excludes model loading and the final journal write. A model hitting the cap or returning several choices earns no credit. Changing both prompt instructions and sampling means the two trials cannot isolate the contribution of either change.

## Limits

Stop the dedicated emulator and its private ADB server after collecting the results. The host and emulator are useful for correctness checks. Measure ARM64 performance, memory, battery and thermal behavior separately on a physical device. Keep results for different templates, tokenizers or quantizations descriptive.
