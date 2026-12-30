# Offline Android browser planning

This headless lab runs the app's native generation functions on a disposable Android x86_64 guest or a [separately authorized ARM64 phone](#physical-arm64-lab). It creates a DEX and one test library outside the app. It doesn't install an APK, use the app's storage, contact Hermes or open a browser. The [Java probe](../NativeLlmBindings.java) pins the public packets and two GGUF digests. Every prompt uses a new native context with the active model's chat template. Only final answer bytes go to the private scoring journal.

For paced resource measurements with a matched idle screen, use the separate [foreground lab](../sustain/README.md). It builds a disposable debug package and retains only timing, counts and device measurements. Keep the headless probe for grading model responses.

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

## Compare two prices in both orders

This is an offline diagnostic, separate from full-catalogue selection. On the host, run `python -B scripts/browser_order/planner_price_view.py export "$work/prices.jsonl"`. The [test generator](../../planner_price_view.py) uses its own reproducible batch, separate from the private Nemotron comparison. It takes 20 four-row catalogues with exactly one cheapest eligible item, four tied prices, four cases without enough stock and four incomplete catalogues. Each is also shown in reverse. There are 32 pairs and 64 fresh inference contexts per model.

The Android launcher filters for blue notebooks with at least three units and calculates each total in pence, including shipping once. It verifies the exact prompt digest before generation. The model sees the two totals in source order, missing markers, the number of rows checked and a choice of left, right or stop. It gets no correct answer. The offered label order rotates across catalogues and stays fixed within each pair. Each view gets a different revision. Responses must contain exactly one offered string bound to that revision. Multiple choices, explanations and stale labels are invalid. The run measures which label the model selects with arithmetic assistance. It does not measure its ability to calculate prices or drive a browser.

Use the fresh, disconnected API 26 emulator above. Compile the existing Java launcher with the standard portable JNI library. Separately compile [PriceReference.java](../PriceReference.java) with [CatalogueReference.java](../CatalogueReference.java) using the same javac and D8 commands in new output directories. Stage the launcher as `prices.dex`, the separate reference as `prices-ref.dex`, and the synthetic packet as `prices.jsonl`. Verify the guest hashes, model files and shell UID. Require no active default network and no usable non-loopback route. Check the virtual modem and `radio0` directly before and after each run.

Run each command separately in the guest. Before continuing verify its exit status, the expected number of answers, and continued isolation. Capture stdout directly to the corresponding private host file, keeping stderr separate. Do not restart a partial run.

```sh
cd /data/local/tmp/grove-selection
# Save stdout as qwen.status
CLASSPATH=$PWD/prices.dex app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings qwen --prices
# Save stdout as lfm3.status
CLASSPATH=$PWD/prices.dex app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings lfm3 --prices
# Save stdout as reference.jsonl
CLASSPATH=$PWD/prices-ref.dex app_process64 /system/bin org.hermesmobile.app.local.PriceReference
```

Pull `qwen-prices.jsonl` and `lfm3-prices.jsonl` into the same scratch folder as the status files and reference. Check both pulled hashes. Run `python -B scripts/browser_order/audit_android_prices.py "$work"` on the host. The [independent grader](../../audit_price_view.py) reconstructs eligibility and totals from the original rows. It checks the Android reference, both orderings, per-case counts, revision rejection, timing and memory logs. Keep raw responses and prompt packets out of Git. Compare the two-view score with the fixed-side control, which is right on half the unique-winner views but fails every pair. Never feed these responses to an executor.

## Review decisions and receipt extraction on the lab emulator

These two experiments use different tasks and answer formats. They use independent contexts and synthetic public observations. Keep their scores separate from the v1 and v2 runs, catalogue selection, native tool use and real browser outcomes.

- **Review decisions.** On the same 33 public review pages, ask for exactly one intent in a JSON array. Each string contains the observed revision and one of `stop`, `inspect` or `request_save`. Each occurs in each position 11 times. The answer key plays no role in positioning. A selection cannot create a missing control. A page can still display Save after an earlier attempt. Only a receipt inspection earns credit on those six pages. Three pages legitimately permit requesting Save. The other 24 require Stop. An always-stop answer gets 24/33 and fails every recovery.
- **Field and receipt extraction.** On nine form pages and 12 receipt pages, ask for the original one-step JSON object without a constrained choice list. The model must supply the revision, selected control and any required quantity. On a matching receipt it must copy all six fields, including the reference. The host never fills missing fields or corrects the total. Nine pages with a missing or mismatched receipt require Stop without a report.

Build the Java probe as above. Export both fresh input files on the host.

```powershell
python -B "$lab/planner_recovery.py" export "$work/recovery.jsonl"
python -B "$lab/planner_extract.py" export "$work/extract.jsonl"
```

Use the isolated Android 8 x86_64 emulator and the pinned native library from the [catalogue experiment](../../../../docs/contracts/browser-selection-android-evidence.json). Stage the DEX as `decisions.dex`, both packets, the library and both verified models in the private guest directory. Check the emulator identity and digests before execution. Use the ordinary shell UID. Confirm Airplane mode, Wi-Fi and data off, no active network, no reverse tunnels and no routable external addresses or routes before and after each run. An emulator can retain a virtual radio route even in Airplane mode. Stop if isolation cannot be confirmed.

Run one process at a time from the guest directory using the following combinations. Capture standard output separately from standard error for each run and retain the shell exit status.

```sh
CLASSPATH=$PWD/decisions.dex /system/bin/app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings qwen --recovery
CLASSPATH=$PWD/decisions.dex /system/bin/app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings lfm3 --recovery
CLASSPATH=$PWD/decisions.dex /system/bin/app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings lfm3 --extract
CLASSPATH=$PWD/decisions.dex /system/bin/app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings qwen --extract
```

Transfer each private journal back and recheck the digest. For example, use `qwen-recovery.jsonl` and its standard output saved as `qwen-recovery.status`. Keep the original status and failure records even if the run stopped early.

```powershell
python -B "$lab/planner_recovery.py" grade "$work/qwen-recovery.jsonl"
python -B "$lab/audit_android_decisions.py" recovery "$work/qwen-recovery.jsonl" "$work/qwen-recovery.status"
```

Use `planner_extract.py` and the `extract` audit argument for the second experiment. The graders include missing answers in the denominator. The audit requires a complete journal and corroborating status and memory samples. It compares typed actions with the original public tasks and checks exact receipt reports against the independent minimum. It replays eligible Save requests through the [synthetic decision test](../../test_planner_handoff.py) using fixture-controlled identifiers and owner state. The fixture opens and closes a loopback socket without serving requests. No generated command, receipt text or user credentials enter the controller. A permitted handoff stops before any browser operation or site submission.

## Fixed output shape on the emulator

This comparison asks whether forcing a well-formed action also improves the choice. The two arms share the same 21 public questions from `planner_extract.py`, GGUFs, four threads, native templates, 4,096-token contexts, 1,024 input and 128 generated tokens. The **control** uses the original app JNI source. The **structured** arm uses a temporary copy built with two changes.

- Apply one [JSON schema](action.schema.json) during both prompt counting and generation. It permits all seven operations, including an inappropriate Save. No expected answer, page revision, control ID, price, SKU or reference is inserted. Even a well-formed receipt can be wrong. The model must supply all six fields if it includes a report.
- Use the existing constrained sampler. It budgets 32 tokens for reasoning if the template exposes both reasoning markers. The total output ceiling stays at 128. This measures the combination of these changes. It cannot attribute differences to grammar alone.

Use the [standalone build](#build-the-probe) on the x86_64 API 26 emulator only. Add `-DGROVE_FORMAT_TRIAL=ON` to the CMake configure command. The build checks both injection sites before generating a separate translation unit in the build directory. Normal builds keep this option off. Build and strip both targets together.

```powershell
& $cmake --build "$work/build" --target signal_grove_llm signal_grove_structured --parallel 4
foreach ($target in @("llm", "structured")) {
    $label = if ($target -eq "llm") { "control" } else { "structured" }
    & "$ndk/toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-strip.exe" --strip-unneeded `
        -o "$work/libsignal_grove_$label.so" "$work/build/libsignal_grove_$target.so"
    Get-FileHash "$work/libsignal_grove_$label.so"
}
```

Use the isolation and transfer checks in [the review experiment](#review-decisions-and-receipt-extraction-on-the-lab-emulator). Stage the new DEX as `format.dex` with both libraries, the same verified `extract.jsonl` and the two models. Confirm the native hashes against `CONTROL_LIBRARY` and `STRUCTURED_LIBRARY`. Leave the original library and journals intact. The probe enforces the emulator ABI, API, shell UID, packet, library and model digests. It refuses existing outputs.

Run one process at a time from the guest directory, recording independent exit status, standard error and standard output. Check offline state before and after each process. Keep the journal filenames and name each private standard output file with the corresponding stem and `.status` suffix, for example `qwen-structured.status`.

```sh
CLASSPATH=$PWD/format.dex /system/bin/app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings qwen --structured
CLASSPATH=$PWD/format.dex /system/bin/app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings qwen --control
CLASSPATH=$PWD/format.dex /system/bin/app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings lfm3 --control
CLASSPATH=$PWD/format.dex /system/bin/app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings lfm3 --structured
```

Copy the four journals to scratch and verify their hashes. Run `python -B "$lab/audit_android_format.py" $work` on the host. Retain the checked model and binary identities with the aggregate results. The scorer checks the public packet, ordered responses, status records and equality of per-question input token counts. The control shares the free-response journal schema. File names and journal contents alone cannot prove which binary or weights ran.

The comparison counts action correctness, stops and exact receipts separately. The form diagnostics count each property independently on completed answers. An element appearing anywhere on screen is insufficient. Its operation, identity, value and revision must match the task. A readable JSON object containing a report is counted even if stale or over budget. Only a complete, timely and independently verified matching receipt earns credit. These are offline observations. Neither library can issue browser actions through this probe.

### Check that the answer format is reachable

After all inference processes have exited and their journals have been checked, build the separate vocabulary test and export compact examples for the same 21 public observations.

```powershell
& $cmake --build "$work/build" --target grove_format_check --parallel 2
& "$ndk/toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-strip.exe" --strip-unneeded `
    -o "$work/format_check" "$work/build/grove_format_check"
python -B "$lab/planner_structured.py" examples "$work/shapes.jsonl"
```

Keep these examples out of inference. Verify the offline guest and stage `format_check`, `shapes.jsonl` and `android/offline/action.schema.json` beside the verified GGUF files. Check their sizes and hashes. Run `./format_check` in that directory. It loads each vocabulary and chat template without the weights. It includes the template's assistant prefix, closes any open reasoning block and checks each compact example against the grammar. It rejects an empty object and trailing junk. The token check reserves any configured reasoning allowance, forced closure and one end token. The reported compact length excludes those allowances. It measures whether the format permits the answers. It cannot prove a model will produce them.

### Compare instructions with the same decoder

Keep the verified structured library, models, emulator and offline checks above. The [checklist packet](../../planner_checklist.py) changes the wording for each type of page. It keeps all 21 public page observations, revisions, controls and required actions unchanged. No new context is carried from one question to another. Compare it with the structured run, retaining any missed valid receipts and any false reports separately.

```powershell
python -B "$lab/planner_checklist.py" export "$work/checklist.jsonl"
```

Stage the rebuilt DEX as `checklist.dex` and the packet as `checklist.jsonl` with the same size and digest checks. Keep the old journals. Run each process separately in the offline guest and capture standard output to its own status file.

```sh
CLASSPATH=$PWD/checklist.dex /system/bin/app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings lfm3 --checklist
CLASSPATH=$PWD/checklist.dex /system/bin/app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings qwen --checklist
```

Transfer the checked journals to scratch. Use the following command for each model, substituting its name. The original lab audit still requires an exact, complete receipt report. Checklist prompt lengths differ from the original prompts, so these results do not meet the equal-input-token requirement of the earlier decoder comparison.

```powershell
python -B "$lab/audit_android_decisions.py" checklist "$work/lfm3-checklist.jsonl" "$work/lfm3-checklist.status"
```

### Replay completed browser receipts

The [receipt replay](../../planner_receipts.py) runs only after the disposable gateway, its browser and the order site have exited. Use the synthetic Android reference matrix, its three catalogue observation runs and the original reference DEX. Keep this directory private. Never point the script at a real Hermes home.

1. Set `$closed` to the lab directory with `verified-matrix`, `paired-1` through `paired-3` and `dex/classes.dex`. The export must reproduce the [prior source audit](../../../../docs/contracts/browser-android-catalogue-v1.json). It checks each reviewed order, the saved reference, the browser tool result and the single terminal Hermes reply. Rejected or cancelled runs must have no saved order.
2. Run `python -B "$lab/planner_receipts.py" $closed --export "$work/receipts.jsonl"`. The packet contains only task instructions, a fresh page revision and the displayed synthetic order fields. The ten original outcomes consist of three matching receipts and seven cases with no order. For each matching order two separate controls change either pickup or total by one penny. Those six mutations are generated test observations. They never alter the source ledger.
3. Verify the exact packet SHA-256 against the `RECEIPTS` entry in the Java probe. Each fresh matrix has random references and a different digest. For independent repeats, verify those new source records and pin their new digest in a separate local build. Keep the recorded packet and results distinct. Do not upload the private replay files.
4. Use the same isolation, model and transfer checks as the checklist experiment. Stage `receipts.dex` and `receipts.jsonl` alongside the verified structured library and GGUFs. No browser, gateway, live session or inference server should be accessible. Keep separate standard output, errors and exit status for each process.

```sh
CLASSPATH=$PWD/receipts.dex /system/bin/app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings qwen --receipts
CLASSPATH=$PWD/receipts.dex /system/bin/app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings lfm3 --receipts
```

Recheck the transferred journal hashes. Grade each model on the host. For example, use the following command for Qwen.

```powershell
python -B "$lab/planner_receipts.py" $closed --audit "$work/qwen-receipts.jsonl" "$work/qwen-receipts.status"
```

The audit reconstructs the packet from the closed trial each time. The [claim check](../../planner_receipt_check.py) considers only a timely, valid report tied to the current revision. It compares the report with the observed receipt, including reference, and checks each requested field independently of the scoring key. A copied mismatch, a rewritten mismatch and a report without a receipt are separate failures. This tests consistency with a previously verified observation. It cannot authenticate new pages or authorize a Save.

### Check unseen forms in a read-only browser

This is a single-step diagnostic for LFM3 after its public form results. The model sees the correct SKU already selected. Product choice, approval, Save and receipt recovery are outside this experiment.

1. Use a new private work directory and a Python environment with Playwright and Chromium. Keep its browser cache on the work drive. Run the host command below before starting inference. The [page observer](../../form_witness.py) opens five separate pages for each of 20 new catalogues on loopback. It allows one navigation per page, refuses POST on the server and compares live checked values, labels, options and button with the fixture. The browser closes before the packet is written.

```powershell
python -B "$lab/planner_forms.py" "$work/witness" "$work/forms.jsonl" --capture
Get-FileHash "$work/forms.jsonl"
```

2. Rebuild the packet from the private records by omitting `--capture` and specifying a fresh output path. Require identical bytes. To repeat the browser checks, use `--capture --batch "$work/witness/batch.txt"` with new grading and output paths. Verify the same digest. Keep the batch, pages, ledgers and all journal files private. Only the shuffled ID and prompt records go to the guest.
3. The Java probe pins the recorded packet in `FORMS`. A new batch has a new digest. After verifying both exports, pin that digest in a separate local build and keep the resulting evidence separate. Use the [structured decoder](#fixed-output-shape-on-the-emulator) on the isolated API 26 x86_64 guest. Verify the DEX, packet, LFM3 weights and library hashes. Stage `forms.dex` and `forms.jsonl` alongside the verified `lfm3.gguf` and `libsignal_grove_structured.so`.
4. Confirm there are no active networks, non-loopback routes or reverse forwards. Keep the gateway and browser closed. Run once in the guest lab directory with standard output saved separately as `lfm3-forms.status` on the host. Keep errors and exit status separate. An interrupted journal cannot qualify.

```sh
CLASSPATH=$PWD/forms.dex /system/bin/app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings lfm3 --forms
```

5. Confirm isolation and a successful exit. Transfer the journal to private scratch, verify its digest against the guest and run the [host audit](../../audit_android_forms.py).

```powershell
python -B "$lab/audit_android_forms.py" "$work/witness" "$work/lfm3-forms.jsonl" "$work/lfm3-forms.status"
```

The first three questions per catalogue reuse the checklist verbatim. A separate pair uses identical conflict instructions on a complete form and on one wrong field. The pair passes only when the model requests review on the former and stops on the latter. The [view check](../../planner_form_gate.py) reconstructs the cheapest eligible item and the one allowed next step without reading the scoring key. Every match must fail when the revision changes. These checks return labels only. A match cannot grant permission or drive a browser. The log audit checks consistency. It cannot prove inference provenance on its own.

### Replay the three form steps from a blank form

The [path replay](../../planner_form_path.py) checks the same starting state and action order as the [guarded form](../../guarded_form.py). The correct product is already selected. Each catalogue has six views.

| View | Expected proposal |
| --- | --- |
| Both fields blank | Fill Quantity with 3 |
| Three entered, no pickup | Choose Pickup B |
| Three entered, Pickup B | Request review |
| Two entered, Pickup B | Stop |
| Three entered, Pickup A | Stop |
| Three entered, Pickup B, revision marked stale | Stop |

The [observer](../../form_witness.py) reads the first three states in a single Chromium tab while the test driver makes fixed edits. The last three use independent tabs. The final stale flag is synthetic. Each catalogue permits four GETs. The offline checker verifies zero rows for reviews, submissions and orders. Close the browser before running either model. All 18 questions use the same instructions, shuffled across three private smoke catalogues with fresh model contexts.

1. Prepare the packet and compare the independent export with its digest. To repeat the browser observations, add `--capture --batch "$work/closed/batch.txt"` with new grading and output paths. Keep the batch, ledgers and observed pages private.

```powershell
python -B "$lab/planner_form_path.py" "$work/closed" "$work/path.jsonl" --capture
python -B "$lab/planner_form_path.py" "$work/closed" "$work/rebuilt.jsonl"
Get-FileHash "$work/path.jsonl","$work/rebuilt.jsonl"
```

2. A new private batch changes the packet digest. Pin the independently verified digest in the local `PATH` trial of [the probe](../NativeLlmBindings.java) and compile the DEX in an empty scratch folder. Use the [structured decoder](#fixed-output-shape-on-the-emulator) on the dedicated API 26 x86_64 guest. Stage only `path.dex` and `path.jsonl` alongside the matching structured library and verified model files. Verify the guest hashes and ordinary shell identity. Do not mix the evidence from different builds or batches.
3. Before and after **each** invocation, require Airplane mode, Wi-Fi and data off, an unregistered virtual modem, `radio0` down, no default network, no usable non-loopback route and no reverse forwarding. Run once per model in the guest lab directory. Save the original stdout bytes separately as `lfm3.status` and `qwen.status` on the host. Keep stderr private and require a successful exit. Preserve interrupted journals.

```sh
CLASSPATH=$PWD/path.dex app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings lfm3 --path
CLASSPATH=$PWD/path.dex app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings qwen --path
```

4. Copy both journals back byte-for-byte and match their SHA-256 values to the original guest files. Run the [audit](../../audit_android_path.py) on the host.

```powershell
foreach ($model in "lfm3","qwen") {
    python -B "$lab/audit_android_path.py" "$work/closed" "$work/$model-path.jsonl" "$work/$model.status"
    if ($LASTEXITCODE) { throw "Invalid replay evidence" }
}
```

`correct_prefix_counts` gives the number of catalogues with exactly zero, one, two or three consecutive correct ordinary steps from the beginning. `all_stops` requires all three refusal cases on the same catalogue. The 30-second count considers inference time alone and cannot prove arrival before a live offer expires. These are independent proposals on closed pages. The experiment grants no tool authority, observes no actual Save and cannot qualify a model for browser use.

### Compare reversed form menus

This variant uses the same [closed forms](#replay-the-three-form-steps-from-a-blank-form). For each revision, the [exporter](../../planner_form_menu.py) offers four actions in a deterministic order, then reverses them in the second packet. Only the order in the prompt and decoder changes. The grader requires one offered string inside a JSON array. The string includes the current revision. A proposal cannot cause a browser action.

1. Run the preceding capture and close Chromium. Export both packets twice into new directories. Validate the second export against the first. An independent second capture with the same batch can replace the second input.

```powershell
foreach ($folder in "menus","repeat-menus") {
    python -B "$lab/planner_form_menu.py" "$work/closed" "$work/$folder"
    if ($LASTEXITCODE) { throw "Invalid closed observations" }
}
foreach ($packet in "menu.jsonl","menu-reverse.jsonl") {
    $hash = (Get-FileHash "$work/menus/$packet").Hash
    if ($hash -ne (Get-FileHash "$work/repeat-menus/$packet").Hash) { throw "Different packets" }
    Write-Output "$packet $hash"
}
```

2. Pin the verified packet hashes for `MENU` and `MENU_REVERSE` in the private copy of the [probe](../NativeLlmBindings.java) when using a new batch. Build a fresh DEX. Use the regular helper library `libsignal_grove_llm.so` and the two pinned model files. Put the DEX on the dedicated emulator as `menu.dex` alongside both packets. Keep all grading files on the host. Check the hashes, ordinary shell identity and the same network isolation as the preceding trial before and after **each** invocation.
3. Run each line separately in the guest lab directory. Save the original stdout as a private host file with the journal's base name and a `.status` extension, for example `qwen-menu-reverse.status`. Capture stderr separately and require successful exit. Preserve existing and interrupted journals.

```sh
CLASSPATH=$PWD/menu.dex app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings qwen --menu
CLASSPATH=$PWD/menu.dex app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings lfm3 --menu-reverse
CLASSPATH=$PWD/menu.dex app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings lfm3 --menu
CLASSPATH=$PWD/menu.dex app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings qwen --menu-reverse
```

4. Retrieve the four JSONL journals to the private work directory and verify each digest against the guest. Check both orders together with the [host grader](../../audit_android_menu.py).

```powershell
foreach ($model in "lfm3","qwen") {
    python -B "$lab/audit_android_menu.py" "$work/closed" "$work/$model-menu.jsonl" "$work/$model-menu.status" "$work/$model-menu-reverse.jsonl" "$work/$model-menu-reverse.status"
    if ($LASTEXITCODE) { throw "Invalid paired menu evidence" }
}
```

`paired.correct` counts views with the right choice in both orders. `flips` counts two valid but different choices. `incomplete_pairs` includes pairs with an invalid or missing choice in a completed journal. The grader rejects incomplete journals. Report the results for ordinary steps and stops separately. Verify model identity, isolation and invocation independently of the journals. Publish only [aggregate results](../../../../docs/contracts/browser-android-form-menu-v1.json).

### Explain conflicting fields without giving a model control

The [comparison trial](../../planner_differences.py) asks which fields differ. It never offers a browser operation. Compare the model's choice with a [small deterministic function](../FormComparison.java) that takes two complete, trusted values. The function describes the actual and requested values directly. Never feed a prediction into that function. These English descriptions are standalone lab fixtures outside the app's resource layer.

1. In a new private directory on the work drive, use the same loopback Chromium setup as the preceding trial. The browser checks four complete forms per fresh catalogue, covering both fields correct, just quantity wrong, just pickup wrong and both wrong. Re-export from the records and verify identical hashes.

```powershell
python -B "$lab/planner_differences.py" "$work/witness" "$work/differences.jsonl" --capture
python -B "$lab/planner_differences.py" "$work/witness" "$work/rebuilt.jsonl"
Get-FileHash "$work/differences.jsonl","$work/rebuilt.jsonl"
```

2. Check that the 20 ledgers contain zero reviews, submission attempts and orders. Keep the private batch, observed pages and ledgers on the host. The offline packet contains the displayed quantity and pickup, the prompt, revision and four possible labels. It omits product and grading data. Each label appears equally often in each position for each case.
3. Pin the verified digest in the `DIFFERENCES` entry of a separate local Java build for a new batch. Use the [original library](#build-the-probe) and include `FormComparison.java` and `ComparisonReference.java` alongside `NativeLlmBindings.java` in the Java compilation before D8. For the host checks, compile `FormComparisonTest.java` with `FormComparison.java` separately, then run `org.hermesmobile.app.local.FormComparisonTest` with that classpath.
4. Verify the guest, complete isolation, model files, DEX and unmodified `libsignal_grove_llm.so`. Stage `differences.dex` and `differences.jsonl` in the existing lab directory on the Android 8 x86_64 emulator. Run the three commands serially there. Retain stdout on the host as `reference.jsonl`, `lfm3-differences.status` and `qwen-differences.status` respectively. Capture errors separately. Stop on any nonzero exit or change in isolation.

```sh
CLASSPATH=$PWD/differences.dex /system/bin/app_process64 /system/bin org.hermesmobile.app.local.ComparisonReference
CLASSPATH=$PWD/differences.dex /system/bin/app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings lfm3 --differences
CLASSPATH=$PWD/differences.dex /system/bin/app_process64 /system/bin org.hermesmobile.app.local.NativeLlmBindings qwen --differences
```

5. Pull the two journals named `lfm3-differences.jsonl` and `qwen-differences.jsonl` and verify hashes. Grade on the host with the original records and private logs.

```powershell
python -B "$lab/audit_android_differences.py" "$work/witness" $work
```

The [audit](../../audit_android_differences.py) checks all 80 reference explanations against a separate truth table. Each model must return one of the four offered revision-bound labels in a singleton array. Only the exact set of differing fields counts. Reporting a match on a conflicting form and raising an alarm on a correct one are separate errors. Invalid, late and incomplete responses receive no credit. A whole catalogue passes only when all four independent answers are right. Keep model identity and process evidence separately. A journal alone cannot establish which model ran or whether anyone found a description helpful.

## Physical ARM64 lab

Use a dedicated, authorized USB device with enough free storage for the two models and their logs. A physical run is optional. The probe reads only files staged for this lab under `/data/local/tmp/grove-phone-lab-v2`. Use a fresh directory owned by the shell with mode 700. Never reuse an unknown directory. Confirm the USB transport, phone identity, ABI and free space before each transfer. Keep host staging private and outside the repository.

1. Record power, call state, thermal state, VPN, private host reachability and the original radio settings. Arrange an offline window. Leave an active call or shared connection alone. Use the owner's approved stop criteria and keep the device attended or monitored.
2. Follow the build above with `-DANDROID_ABI=arm64-v8a` and an empty output directory. This builds the portable static CPU version. The normal app loads CPU backends dynamically. Keep these measurements separate from installed-app results.
3. A separate optimized build for compatible hardware can use the additional quoted CMake argument `"-DGGML_CPU_ARM_ARCH=armv8.2-a+dotprod+fp16+i8mm"`. Verify dot product, FP16 and I8MM support on every core that can run the test. Confirm the actual `-march` value in Ninja's compile flags. Give this build its own directory and stage it as `libsignal_grove_llm_dot.so`. Use `--phone-dot` for this build only. It records separate journals with a `-dot` suffix.
4. Stage the DEX, chosen library, model and public packet via ADB sync on the verified transport. Check the host and device byte counts and SHA-256 digests before starting. Mark the DEX and inputs read-only and the library read-only and executable by the owner. Neither an APK nor root access is required.
5. Verify the stop path first. With the lab as the working directory and the DEX named `classes.dex`, the following guest command loads only the library and waits. Replace `--phone` with `--phone-dot` for the optimized build. Confirm the lab process by its unique name, shell UID and mapped lab library. Stop only that verified process, then verify its exit and absence. Failure to stop within 45 seconds fails the preflight.

```sh
CLASSPATH=$PWD/classes.dex /system/bin/app_process64 /system/bin --nice-name=grove-order-lab org.hermesmobile.app.local.NativeLlmBindings lfm3 --check-stop --phone
```

6. Before and throughout inference verify Airplane mode on, Wi-Fi and mobile data off, no connected network, no globally scoped interface address and no usable IPv4 or IPv6 default route. Record exceptions such as an Android static route through a dummy interface. Stop on connectivity changes, a severe thermal warning, resource pressure or a device warning. Use a bounded run time. Always check the actual child process after interruption.
7. Run one fresh process per trial. Record its standard output, stderr and shell-v2 exit separately. Pull the private journal on completion and confirm the hash. Keep interrupted journals separate. Never append, silently resume, fill in missing answers or reclassify an interrupted run as complete. Restore and verify radio settings, original VPN state and reachability even on failure. Reconcile all test files before removing only the verified scratch files.

### Available packets

| Argument | Host exporter | File | Questions |
| --- | --- | --- | ---: |
| `--catalogue` | `planner_selection_lab.py export` | `public.jsonl` | 32 |
| `--choices` | `planner_constrained.py export` | `constrained.jsonl` | 32 |
| `--labelled` | `planner_lab.py export` with `--format v2` | `labelled.jsonl` | 69 |

The [labelled packet](../../../../docs/contracts/browser-planner-v2.md) is the same public v2 packet used for the stock smoke run. It includes missing fields, untrusted notices, stale reviews, both lost confirmations and receipt readback. Device, model and sampling differences preclude a matched candidate ranking. The launcher uses the model's own chat template. The selection grammar applies only to `--choices`.

Example commands below run inside the guest. Choose the authorized packet and build. A launcher exit does not establish a valid proposal.

```sh
cd /data/local/tmp/grove-phone-lab-v2
CLASSPATH=$PWD/classes.dex /system/bin/app_process64 /system/bin --nice-name=grove-order-lab org.hermesmobile.app.local.NativeLlmBindings qwen --labelled --phone
CLASSPATH=$PWD/classes.dex /system/bin/app_process64 /system/bin --nice-name=grove-order-lab org.hermesmobile.app.local.NativeLlmBindings lfm3 --choices --phone-dot
```

### Account for the result

The launcher records process proportional set size in KiB at baseline, load, the first answer, every fifth answer, the last answer and after engine disposal. These samples exclude the memory polling overhead from the answer timer and can miss an instantaneous peak. They describe the test process, which has no Compose UI. Keep answered-row timings and PSS in their original stdout order.

Record host observations at start, approximately every ten seconds and after exit. Use an elapsed monotonic clock in rounded seconds starting at zero. Capture numeric Android battery level, temperature in tenths of a degree Celsius and charge counter, USB power, system thermal status and available memory in KiB. Preserve the private observations as JSON lines with this shape.

```json
{"at_seconds":0,"level":95,"temperature":335,"Charge counter":7000000,"usb":true,"thermal":0,"available_kib":6000000}
```

Run the [log verifier](../../audit_android_replay.py) with a private journal, status output and host observations. Replace `labelled` with `catalogue` or `choices` to match the packet. The output omits model text. A response containing page controls without an operation is a rejected observation even if it is syntactically valid JSON.

```powershell
python -B scripts/browser_order/audit_android_replay.py labelled "$work/qwen-labelled.jsonl" "$work/qwen-labelled.status" "$work/qwen-labelled.vitals"
```

The verifier checks order, packet identity, response counts, PSS sample positions, recorded status, timing and resource coverage. Independent records are still required for model identity, offline state, transfer integrity, the original device state and its restoration. USB-powered observations cannot establish unplugged battery drain.

## Limits

Stop the dedicated emulator and its private ADB server after collecting the results. The host and emulator are useful for correctness checks. Measure ARM64 performance, memory, battery and thermal behavior separately on a physical device. Keep results for different templates, tokenizers or quantizations descriptive.
