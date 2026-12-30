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
