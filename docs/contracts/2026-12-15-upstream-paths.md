# Hermes source paths and catalog retirement, 15 December 2026

[The 14 December inspection](https://github.com/DionCroft/Signal_Grove/actions/runs/49231229239/job/151456235693) stopped with 14 missing paths on each tree. Both pinned checks now produce a drift report and **exit 2, review required**. The [client baseline](hermes-baseline.json) stays unchanged.

| Inspected tree | Used handlers changed | Added management routes | Changed source modules |
| --- | ---: | ---: | ---: |
| [Stable, `0d1146454c1f98757ec420f14ab480c29dc8367e`](https://github.com/NousResearch/hermes-agent/tree/0d1146454c1f98757ec420f14ab480c29dc8367e) | 450 | 23 | 242 |
| [Main, `fa49b1d5b6d0339d12539b5d41043a5dc33df76d`](https://github.com/NousResearch/hermes-agent/tree/fa49b1d5b6d0339d12539b5d41043a5dc33df76d) | 459 | 25 | 243 |

## What the checker verifies

Only these exact commits inherit the ten previously reviewed path moves plus three newly split sources. The checker tracks the [plugin migration package](https://github.com/NousResearch/hermes-agent/tree/0d1146454c1f98757ec420f14ab480c29dc8367e/hermes_cli/left_core_migration), [MCP OAuth flows](https://github.com/NousResearch/hermes-agent/blob/0d1146454c1f98757ec420f14ab480c29dc8367e/tools/mcp/auth/flows.py) and [legacy room import](https://github.com/NousResearch/hermes-agent/blob/0d1146454c1f98757ec420f14ab480c29dc8367e/persistence/sqlite/gateway/_hosted_rooms_legacy_import.py) under their original keys. Changes to any of the 17 newly tracked supporting files also require review.

The remaining missing file is `hermes_cli/mcp_catalog.py`. The [stable router](https://github.com/NousResearch/hermes-agent/blob/0d1146454c1f98757ec420f14ab480c29dc8367e/hermes_cli/web_routers/mcp.py#L430-L442) and [main router](https://github.com/NousResearch/hermes-agent/blob/fa49b1d5b6d0339d12539b5d41043a5dc33df76d/hermes_cli/web_routers/mcp.py#L430-L442) retain both routes. Listing returns empty entries and diagnostics. Installation returns HTTP 410. The checker requires the exact missing module, router digest, routes and handler names, and records `removed_mcp_catalog` as a review finding even when the route list is unchanged. New pins need fresh inspection.

## Remaining review

Both trees drop all four watched catalog install fields. The [MCP auth route](https://github.com/NousResearch/hermes-agent/blob/0d1146454c1f98757ec420f14ab480c29dc8367e/hermes_cli/web_routers/mcp.py#L222) now uses `{name:path}` in place of `{name}`. The [Kanban comment author](https://github.com/NousResearch/hermes-agent/blob/fa49b1d5b6d0339d12539b5d41043a5dc33df76d/plugins/kanban/dashboard/plugin_api.py#L844-L855) defaults to null and [attribution prefers a verified login](https://github.com/NousResearch/hermes-agent/blob/fa49b1d5b6d0339d12539b5d41043a5dc33df76d/plugins/kanban/dashboard/plugin_api.py#L56-L85). Check client behavior and review the remaining handler changes against supported versions before accepting a new baseline.

## Evidence and reproduction

The local Python 3.14.2 replay supplied saved Git tree metadata for these commits to the [checker](../../scripts/check_hermes_contract.py) and used its normal blob verification, AST extraction and comparison. It checked 261 distinct files per pin, 298 distinct Git blobs across the pair. The focused suite passed 228 tests, including [negative checks](../../scripts/tests/test_hermes_upstream_paths.py) that omit each required file in turn. No upstream code was executed. This static review leaves the hosted workflow, installed servers and live interoperability unverified.

To repeat against GitHub, use the two full SHAs above as `stable_commit` and `main_commit` in the [Hermes compatibility workflow](../../.github/workflows/hermes-compatibility.yml). The expected reports flag review on both commits. An incomplete read still exits 3.

## Check the two saved reports offline

Extract the JSON artifacts from the exact-pin run above. Confirm that each original inspection exited 2. From the repository root, supply their paths to the [evidence verifier](../../scripts/verify_hermes_drift_evidence.py).

```sh
python -I -B scripts/verify_hermes_drift_evidence.py --stable hermes-contract-latest.json --main hermes-contract-main.json
```

Exit 0 confirms only that both reports reproduce these **open findings**. The result retains `mobile_review_required: true` and `compatibility_accepted: false`. The verifier compares the original baseline ID and both exact refs, then checks SHA-256 digests of each contract and the rest of the report, including every finding. It permits different cache hit and download counts totaling 265 source lookups per pin, including shared paths. Missing files, changed content or inconsistent counters produce exit 3.

This checks saved evidence only. It cannot authenticate the original run or certify a server. Keep the original compatibility gate and its exit status.
