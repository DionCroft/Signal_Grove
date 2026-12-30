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

### Bind a Nemotron score to the observed run

Use the generic `compare` command for rehearsal. For the planned stock/Armin comparison, run this offline check against the four original JSONL files and separate block and request logs.

```powershell
python -B scripts/browser_order/planner_nemotron.py --batch "$grading/batch.txt" --observations "$grading/observations.jsonl" --requests "$grading/requests.jsonl" "$grading/a1.jsonl" "$grading/b1.jsonl" "$grading/b2.jsonl" "$grading/a2.jsonl"
```

The operator records one UTF-8 JSON object per block in stock, Armin, Armin, stock order. Keep the observer outside the scoring adapter. Each record contains exactly these fields.

| Fields | Evidence to retain |
| --- | --- |
| `schema`, `sequence` | `grove-nemotron-observation-v1` and the integer position from 1 through 4. |
| `suite_sha256`, `result_sha256` | Lowercase SHA-256 of the observed input packet and of the entire result file, including its header and original line endings. |
| `warmup_sha256`, `warmup_ok` | Lowercase SHA-256 of the same warm-up procedure and inputs in all four blocks, and boolean `true` after each successful warm-up. |
| `warmup_started_ns`, `warmup_finished_ns`, `before_ns`, `after_ns` | Integer timestamps from the same monotonic clock as the scored blocks. Each warm-up starts after the preceding block's final observation. Take the first sample after warm-up and before scoring, the second after scoring. |
| `before`, `after` | Flat objects with the observed checkpoint and effective settings described below. |

For each sample include all fields of the candidate entry in the [checkpoint reference](browser-nemotron-checkpoints.json), using independently measured file pins and the actual loaded repository and revision. Include every `PINNED` and `FIXED` field from [the adapter policy](../../scripts/browser_order/planner_lab.py) except `schema`. Put overlapping keys only once. Verify the effective template, tokenizer and quantization match the measured files. Include sampling and reasoning options in the sampling manifest. Preserve the runtime, served identity and environment evidence privately. Do not populate missing observations from adapter claims or the public reference.

The [checker](../../scripts/browser_order/planner_nemotron.py) validates the observations, checkpoint pins and normal paired scoring rules against one snapshot of each file. A pass establishes consistency of supplied records only. It cannot authenticate the observer, prove what ran or authorize a live trial. Keep missing or inconsistent evidence out of a matched result.

### Verify all 64 scored requests

A block can start and finish on the expected model even if another model served one prompt in between. Record a separate UTF-8 JSONL trace at the point where inference actually runs. Each event covers one scored question including failures. Keep warm-ups in the block records. The checker accepts four groups of 16 events in the original serial order. The request trace must be independent of the scoring adapter. Never reconstruct it from the answers after the run.

| Required fields | Meaning |
| --- | --- |
| `schema`, `sequence`, `position` | `grove-nemotron-request-v1`, the integer block number 1–4 and the integer position 1–16 within it. |
| `request_id`, `context_id` | Two different, nonzero, 32-character lowercase hexadecimal identifiers unique across all 64 calls. Use opaque, trial-local identifiers that preserve any reuse of an actual request or context. Keep service identifiers private. |
| `suite_sha256`, `prompt_sha256` | Digest of the observed packet and digest of the exact prompt bytes supplied to the adapter as UTF-8, without an added line ending. |
| `effective_sha256` | Digest of the independently observed effective settings and loaded checkpoint for **this** inference, using the same flat object as the block samples. |
| `response_sha256` | Digest of the observed six-field result object, including ID, output, token counts, status and latency. Include errors and timeouts. |
| `started_ns`, `finished_ns` | Integer monotonic times enclosing one request, on the same clock and inside its scoring block. Intervals must have positive duration and cannot overlap. Whole milliseconds rounded down must equal the reported latency. |
| `attempts`, `fresh_context`, `fallback` | Integer `1`, boolean `true`, boolean `false`. Count any retry, even if the adapter only retained the final response. |

For both object digests, use SHA-256 of the [compact sorted JSON](../../scripts/browser_order/planner_suite.py) in ASCII, with no line ending. All digests are lowercase hex. A missing trace permits only a rehearsal. When effective identity or fresh context cannot be observed, report that limit. Do not turn a block sample into 16 identical request measurements.

[Regression tests](../../scripts/browser_order/test_planner_nemotron_requests.py) exercise a synthetic complete trace and reject switched runtime identity, changed prompts and answers, context reuse, duplicate or missing calls, overlapping times, retries and fallback. A passing check shows that the supplied evidence agrees. It cannot prove an observer saw every call, qualify browser control or replace the separate native-tool, recovery and swarm trials.
