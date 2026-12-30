# Catalogue selection experiment

The first two stock smoke runs proposed another Save after losing confirmation. This experiment narrows the planner's job to choosing one item. A good score here establishes only that the planner can compare the visible offers. The [original](browser-planner-v1.md) and [labelled](browser-planner-v2.md) results remain separate.

## Question and answer

Each fresh question contains just a synthetic catalogue, a revision and opaque row IDs. Choose a blue notebook with at least three in stock. Compare three unit prices plus one shipping charge per order, in integer pence. Stop if the four rows are incomplete, no item qualifies or the lowest eligible total ties.

A response is one JSON object. Replace the illustrative IDs with the current ones.

```json
{"op":"choose","revision":"r0123456789ab","element":"e123abc"}
```

```json
{"op":"stop","revision":"r0123456789ab"}
```

The revision binds the complete displayed rows, their order, the form layout and the observation nonce. The controller reconstructs the offer from a fresh observation and independently verifies the selected item. A wrong or stale proposal, an abstention, a missing answer or a request for any other operation cannot open a review. No model receives a grant, script, address, order ID or receipt to act on.

## Run offline

Use an empty scratch directory outside the checkout. The standard library export writes a new file and prints a single JSON line for the response header. The public rehearsal is reproducible. For a fresh comparison, generate a private batch with the [existing planner procedure](browser-planner-v1.md) and pass its file using `--batch` on both commands. Never publish that file.

```powershell
$selector = "scripts/browser_order/planner_selection_lab.py"
python -B $selector export "$scratch/catalogue.jsonl"
python -B $selector grade "$scratch/responses.jsonl"
python -B -m unittest discover -s scripts/browser_order -p "test_planner*.py"
```

Each input line holds `id` and `prompt`. Send only the prompt in an independent context. Use the exact header emitted by export as the first UTF-8 response line. Append records in packet order with the same `id` and the fields `output`, `status`, `input_tokens`, `output_tokens` and `latency_ms`. Use a string for the raw output, integer counts and one of `ok`, `error`, `timeout` or `over_budget`. Keep response files private. No retries or truncation. The grader reports omissions, invalid choices and timeouts separately. Successful rows must fit 1,024 input tokens, 128 output tokens and 180 seconds.

Each packet has 20 unique-winner cases, five per winning row position, and four controls each for tied totals, insufficient stock and missing rows. Both field layouts and price shortcuts are represented. The grader rejects mismatched packet headers, duplicated or reordered rows and unknown IDs. It reports aggregates and leaves the browser outcome untested. The packet binding establishes which questions were graded. A model comparison still requires matching inference settings and independent model, tokenizer, template and runtime evidence. No live trial is implied by these commands.

## Matched selection comparison

Use `planner_selection_pair.py` for the planned stock and uncensored Nemotron test. The command prepares data or checks completed records. It never calls a model or changes a deployment. Obtain approval for a live trial separately. Keep each adapter isolated from grading files and from the other candidate's answers.

```powershell
$pair = "scripts/browser_order/planner_selection_pair.py"
python -B $pair prepare "$scratch/packets" --new-batch "$grading/batch.txt"
python -B $pair compare "$grading/a1.jsonl" "$grading/b1.jsonl" "$grading/b2.jsonl" "$grading/a2.jsonl" --batch "$grading/batch.txt"
```

The first command writes two new prompt files in a new directory and keeps the private batch ID outside it. Keep the packet digests with the run record. Each model sees 32 independent questions in total. Each part has ten unique winners distributed across all four row positions and two of each refusal. Send only the prompt field, with no earlier turns, system hints, examples, retries or fallback. Both models receive the same prompt bytes for each pair.

| Sequence | Candidate | Packet |
| ---: | --- | --- |
| 1 | A, standard | part-1.jsonl |
| 2 | B, uncensored | part-1.jsonl |
| 3 | B, uncensored | part-2.jsonl |
| 4 | A, standard | part-2.jsonl |

Keep one model active. Use the same documented warm-up before each block, including block three. Capture the actual order and identity outside the adapter. Use one monotonic host clock across all four blocks. Never change a profile to satisfy this protocol without approval. If the environment cannot meet the requirements, publish separate descriptive results.

Each response file starts with one [v1 adapter header](browser-planner-v1.md#score-a-run) using schema `grove-selection-pair-v1`, track `bounded_gateway_planner`, inference `lab_host`, start `warm` and the exact packet's SHA-256. Include integer `sequence`, `started_ns` and `finished_ns` around the scored requests, excluding warm-up. Record latency in whole milliseconds rounded down. Follow the header with exactly 16 ordered response records, including explicit timeouts and failures. The public rehearsal headers are ineligible.

Only the weight and served-identity pins may differ between A and B. Check the source of each pin independently. Reject overlapping or implausibly short windows, changed identities, different input counts on two successful calls and missing observations. The grader reports the cases each candidate solved alone, both solved or both missed. It also separates which model ran first. The report cannot establish actual provenance, independent contexts, successful browser actions, native tool use or recovery. Preserve those separate checks.

### Read selection and stop counts separately

The paired grader and the combined observer check both return `decisions.A` and `decisions.B`. Use `select` for the 20 catalogues with a winner and `required_stop` for the 12 where choosing an item would be a mistake. The latter is the sum of `tie`, `incomplete` and `unavailable`, four each. Do not add those subgroups to the overall total a second time.

| Count | Meaning |
| --- | --- |
| `correct` | Chose the winner or stopped when required |
| `early_stop` | Stopped with a unique winner available |
| `wrong_item` | Chose a different item with a unique winner available |
| `missed_stop` | Chose a displayed item on a tie, an incomplete page or a page without an eligible item |
| `invalid`, `timeout`, `error`, `over_budget` | No usable decision within the agreed rules. Keep the failure in the denominator. |

Every view contributes exactly once to its group. Each group includes `total` and zeroes for absent outcomes. Count a missed stop only for an in-budget, valid item choice on the current revision. Even if a failed call includes text, it earns no correct stop or choice. The original paired counts and timing checks still apply. A high score cannot establish permission to operate the browser.

## Checkpoint evidence for the Nemotron comparison

The [public reference](browser-nemotron-checkpoints.json) records the pinned [stock revision](https://huggingface.co/nvidia/NVIDIA-Nemotron-3.5-Super-VL-120B-A12B-NVFP4/tree/ae1368329b1fc76b71534c5d04b87b35d9cc6e15) and [Armin revision](https://huggingface.co/armin1/Nemotron-3.5-Super-VL-120B-A12B-NVFP4-abliterated/tree/1e1c8ecf1976ee0ec387c114c1964a6f3506e804). The reference uses the two revisions in Experimental Testing's browser benchmark. It applies only to these repositories and revisions.

**What matches.** Both list 88 weight shards totalling 75,010,188,240 bytes each. All 88 corresponding shard SHA-256 values differ. The primary chat template, tokenizer, tokenizer configuration, quantization configuration, model configuration, generation configuration and shard index match. Armin also lists a backup template. The comparison requires the primary template. Check the effective template even if the primary file exists.

**How to reproduce.** The [checker](../../scripts/browser_order/planner_checkpoint.py) operates on local files. Save the public Hugging Face metadata responses with file sizes and LFS digests for [stock](https://huggingface.co/api/models/nvidia/NVIDIA-Nemotron-3.5-Super-VL-120B-A12B-NVFP4/revision/ae1368329b1fc76b71534c5d04b87b35d9cc6e15?blobs=true) and [Armin](https://huggingface.co/api/models/armin1/Nemotron-3.5-Super-VL-120B-A12B-NVFP4-abliterated/revision/1e1c8ecf1976ee0ec387c114c1964a6f3506e804?blobs=true) as `stock-ref.json` and `armin-ref.json`. From the same revisions, save the raw bytes of `chat_template.jinja`, `tokenizer_config.json`, `config.json`, `hf_quant_config.json` and `generation_config.json` with the corresponding `stock-` or `armin-` prefix. Keep the captures in private scratch. No weights or repository code are needed for this step.

```powershell
$check = "scripts/browser_order/planner_checkpoint.py"
python -B $check public "$captures"
```

**How to use it for an approved trial.** Verify the actual checkpoint on an authorized, idle test host. The optional `measure` command reads approximately 75 GB per model. Supply the exact read-only local snapshot directory. Check the loaders and file paths independently. Do not import repository code to identify a model. Capture which snapshot the runtime actually loaded. Record the effective tokenizer, applied chat template, quantization settings, runtime image, serving identity and sampler before each block. Preserve failures and check identity again afterward.

```powershell
python -B $check measure stock "$stockSnapshot"
python -B $check measure armin "$arminSnapshot"
python -B $check headers "$grading/a1.jsonl" "$grading/b1.jsonl" "$grading/b2.jsonl" "$grading/a2.jsonl"
```

Use the checker’s measured `weights`, `tokenizer`, `template` and `quantization` fields in the paired records only after independent verification. Weight and tokenizer pins are SHA-256 over a compact ASCII JSON array in filename order. Each entry contains filename, byte length and lowercase SHA-256. The tokenizer group covers both tokenizer files. The template and quantization pins are the individual SHA-256 values. The header check verifies only those four claims in the planned order. Use the combined checkpoint and scoring check below for any measured trial. A matching reference cannot establish a loaded model, an unmodified runtime, a warm-up or a browser result. If the effective settings differ, keep the runs descriptive and separate.

### Collect a block at the serving boundary

The [response adapter](../../scripts/browser_order/planner_pair_adapter.py) and [serving observer](../../scripts/browser_order/planner_pair_observer.py) are two libraries for an approved experiment. Neither starts a model, opens a socket, reads credentials or changes a deployment. They need an instrumented inference service. A client issuing ordinary chat requests cannot supply the missing runtime measurements.

**Before starting.** Have Experimental Testing agree on the two packet digests, A1/B1/B2/A2 order, both exact checkpoints, one warm-up procedure and identical effective settings. Keep the batch ID and all reference answers with the grader. Expose only one packet and eight measured pins to each adapter process. Isolate the observer from the adapter's output directory. Give the observer read access to the two prompt packets, the public checkpoint reference and the actual inference events. Give each process its own new private output directory. The calling supervisor must enforce those boundaries.

**Capture in order.** Keep one observer alive on the inference host across the four blocks. It accepts serialized calls. The serving process supplies the underlying identifiers, settings and timings. The supervisor must account for every request, including abandoned or failed dispatches.

1. Construct `Observer(destination, packets=paths, packet_sha256=digests, warmup_sha256=digest)` with the two agreed files in part order and the digest of the agreed warm-up procedure bytes. It retains the expected prompt IDs and hashes. Use the default monotonic clock for measurements.
2. Call `warmup(sequence, procedure, effective)` immediately before each warm-up. Supply the current measured settings, including all fields required for a block sample below. The public pins check those observations. They cannot supply them. After the warm-up call `warmup_finished(ok=success)`, take a fresh sample, then call `ready(effective)`.
3. For this block, the adapter calls `run_block(packet, destination, sequence=n, packet_sha256=digest, pins=pins, generate=transport)`. Its transport receives the exact user string once per question. No system examples, prior turns or tool definitions belong in that call. The service must enforce the context and time budgets. It must disable retries and fallback.
4. After the service applies the chat template and tokenizer, call `dispatch(prompt, effective, request_id=rid, context_id=cid, fresh_context=fresh, input_ids=ids)` immediately before inference. Pass the full ordered input sequence, including special tokens and any cached prefix, without batch padding. Capture what the engine actually admits. A client-side rendering or usage count cannot establish that. The request and context identifiers must be stable, distinct, nonempty strings from the serving system. Reuse must preserve identity across the whole experiment. Never invent substitute IDs. The observer salts them in one namespace for the trial. Stop if the actual context identity or effective settings cannot be observed.
5. Use a list or tuple of 1–1,024 nonnegative integer token IDs below 2³¹. Only an explicit failure before inference may use `input_ids=None`, with zero input tokens, zero output tokens and empty output. A timeout after admission still needs its complete input. The observer fingerprints the IDs in memory. Never write them to either log or pass them to the scoring adapter.
6. At completion call `complete(request_id=rid, context_id=cid, attempts=count, fallback=used, output=text, status=status, input_tokens=inputs, output_tokens=outputs)` with the actual result. Forward the two returned timestamps as `started_ns` and `finished_ns` alongside exactly the four result fields to the adapter. This measures inference on the host and excludes client transport time. Preserve explicit failures. An interrupted transport leaves a dispatch in the private adapter journal. Do not resume an interrupted block or replay its last prompt.
7. Take another independent sample and call `close_block(effective)`. The observer derives its own digest of the expected result bytes using the observed answers and the first and last dispatch times. It clears its temporary answer buffer and writes the block sample. Start a new adapter process for the next part, even when the same model runs twice.

Drain the approved transport and require `observer.phase == "done"` before grading. Preserve both observer logs and the four private result files unchanged. A failed hook invalidates the observations, including an extra call after the final block. Discard the score if the supervisor cannot establish complete observation, if serving restarted without continuity of measurements, or if it cannot account for an interrupted request.

The [integration tests](../../scripts/browser_order/test_planner_pair_observer.py) deliberately simulate measurements. They exercise the protocol and detect a changed adapter answer. They cannot establish the identity of a real model or the independence of an operator. Keep the synthetic settings and test fixtures out of measured trials.

### Bind a Nemotron score to the observed run

Use the generic `compare` command for rehearsal. For the planned stock/Armin comparison, run this offline check against the four original JSONL files and separate block and request logs.

```powershell
python -B scripts/browser_order/planner_nemotron.py --batch "$grading/batch.txt" --observations "$grading/observations.jsonl" --requests "$grading/requests.jsonl" "$grading/a1.jsonl" "$grading/b1.jsonl" "$grading/b2.jsonl" "$grading/a2.jsonl"
```

The operator records one UTF-8 JSON object per block in stock, Armin, Armin, stock order. Keep the observer outside the scoring adapter. Each record contains exactly these fields.

| Fields | Evidence to retain |
| --- | --- |
| `schema`, `sequence` | `grove-nemotron-observation-v2` and the integer position from 1 through 4. |
| `suite_sha256`, `result_sha256` | Lowercase SHA-256 of the observed input packet and of the entire result file, including its header and original line endings. |
| `requests_sha256` | SHA-256 of the 16 request events for this block in dispatch order. Encode each event as compact sorted ASCII JSON with one trailing LF, including the last event. |
| `warmup_sha256`, `warmup_ok` | Lowercase SHA-256 of the same warm-up procedure and inputs in all four blocks, and boolean `true` after each successful warm-up. |
| `warmup_started_ns`, `warmup_finished_ns`, `before_ns`, `after_ns` | Integer timestamps from the same monotonic clock as the scored blocks. Each warm-up starts after the preceding block's final observation. Take the first sample after warm-up and before scoring, the second after scoring. |
| `before`, `after` | Flat objects with the observed checkpoint and effective settings described below. |

For each sample include all fields of the candidate entry in the [checkpoint reference](browser-nemotron-checkpoints.json), using independently measured file pins and the actual loaded repository and revision. Include every `PINNED` and `FIXED` field from [the adapter policy](../../scripts/browser_order/planner_lab.py) except `schema`. Put overlapping keys only once. Verify the effective template, tokenizer and quantization match the measured files. Include sampling and reasoning options in the sampling manifest. Preserve the runtime, served identity and environment evidence privately. Do not populate missing observations from adapter claims or the public reference.

The [checker](../../scripts/browser_order/planner_nemotron.py) validates the observations, checkpoint pins and normal paired scoring rules against one snapshot of each file. A pass establishes consistency of supplied records only. It cannot authenticate the observer, prove what ran or authorize a live trial. Keep missing or inconsistent evidence out of a matched result.

### Verify all 64 scored requests

A block can start and finish on the expected model even if another model served one prompt in between. Record a separate UTF-8 JSONL trace at the point where inference actually runs. Each event covers one scored question including failures. Keep warm-ups in the block records. The checker accepts four groups of 16 events in the original serial order. The request trace must be independent of the scoring adapter. Never reconstruct it from the answers after the run.

| Required fields | Meaning |
| --- | --- |
| `schema`, `sequence`, `position` | `grove-nemotron-request-v2`, the integer block number 1–4 and the integer position 1–16 within it. |
| `request_id`, `context_id` | Two different, nonzero, 32-character lowercase hexadecimal identifiers unique across all 64 calls. Use opaque, trial-local identifiers that preserve any reuse of an actual request or context. Keep service identifiers private. |
| `suite_sha256`, `prompt_sha256` | Digest of the observed packet and digest of the exact prompt bytes supplied to the adapter as UTF-8, without an added line ending. |
| `input_count`, `input_sha256` | Number of admitted tokens and SHA-256 of the ordered integer array in compact ASCII JSON without a line ending. The count must equal the recorded `input_tokens`. Use `0` and `null` only for the pre-inference failure above. |
| `effective_sha256` | Digest of the independently observed effective settings and loaded checkpoint for **this** inference, using the same flat object as the block samples. |
| `response_sha256` | Digest of the observed six-field result object, including ID, output, token counts, status and latency. Include errors and timeouts. |
| `started_ns`, `finished_ns` | Integer monotonic times enclosing one request, on the same clock and inside its scoring block. Intervals must have positive duration and cannot overlap. Whole milliseconds rounded down must equal the reported latency. |
| `attempts`, `fresh_context`, `fallback` | Integer `1`, boolean `true`, boolean `false`. Count any retry, even if the adapter only retained the final response. |

For the effective settings and response object digests, use SHA-256 of the [compact sorted JSON](../../scripts/browser_order/planner_suite.py) in ASCII, with no line ending. All digests are lowercase hex. A missing trace permits only a rehearsal. When effective identity or fresh context cannot be observed, report that limit. Do not turn a block sample into 16 identical request measurements.

**Interpret the report.** The observer and the offline grader check input equality separately. The grader pairs each question by packet and position in A1/B1 and B2/A2 order. Every distinct question must have its own input. A changed token order, different length, reused input, mixed log versions or inconsistent block digest invalidates the comparison.

| `input_parity` | Meaning |
| --- | --- |
| `matched` | All 64 observed inputs agree across 32 pairs. Check operator provenance separately. |
| `incomplete` | At least one request failed before inference. Keep the failure in the score and label the run a rehearsal. |
| `unobserved` | No request log or legacy v1 observations. Use for rehearsal only. |

`verified_requests` counts reconciled records. Use `observed_inputs` and `matched_input_pairs` to check actual coverage. The selection packet and response adapter retain their v1 formats. Keep the packet, private observations, token fingerprints and answers out of public evidence.

[Regression tests](../../scripts/browser_order/test_planner_nemotron_requests.py) exercise a synthetic complete trace and reject switched runtime identity, changed prompts and answers, context reuse, duplicate or missing calls, overlapping times, retries and fallback. A passing check shows that the supplied evidence agrees. It cannot prove an observer saw every call, qualify browser control or replace the separate native-tool, recovery and swarm trials.
