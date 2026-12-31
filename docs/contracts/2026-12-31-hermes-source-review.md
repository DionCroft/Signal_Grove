# Hermes source compatibility · 31 December 2026

The checker inspected [Hermes v1.1.2](https://github.com/NousResearch/hermes-agent/tree/d8778557d325ba4ad5c7da02ec9717c7e7b72e66) and [upstream main](https://github.com/NousResearch/hermes-agent/tree/c4cdf6b0daeb7633e4b3145ebe3cba37b2d43aec) without importing or executing upstream code. **Both inspections remain open for behavior review.** The [checker](../../scripts/check_hermes_contract.py) returned 2 for each. Its older baseline is [the November implementation contract](hermes-baseline.json). A changed source fingerprint does not establish a broken user interaction.

| Static observation | v1.1.2 | Main |
| --- | ---: | ---: |
| Verified source reads including shared paths | 270 | 270 |
| Removed watched API routes | 0 | 0 |
| Management paths missing in their old spelling | 1 | 5 |
| Changed watched handler keys including absent and introduced bindings | 657 | 696 |
| Missing previously tracked handler keys | 148 | 149 |
| Changed watched field keys including relocations | 15 | 15 |

## Client-facing changes

- **Schema discovery.** [Stable](https://github.com/NousResearch/hermes-agent/blob/d8778557d325ba4ad5c7da02ec9717c7e7b72e66/hermes_cli/web_server.py#L218-L227) uses `/openapi.json`. [Main](https://github.com/NousResearch/hermes-agent/blob/c4cdf6b0daeb7633e4b3145ebe3cba37b2d43aec/hermes_cli/web_server.py#L218-L232) explicitly sets `/api/openapi.json` behind its authentication gates. Both call the same direct subclass of FastAPI. The checker binds the entire bootstrap at each exact commit.
- **MCP server names.** [Stable](https://github.com/NousResearch/hermes-agent/blob/d8778557d325ba4ad5c7da02ec9717c7e7b72e66/hermes_cli/web_routers/mcp.py#L236) uses `{name:path}` for auth. [Main](https://github.com/NousResearch/hermes-agent/blob/c4cdf6b0daeb7633e4b3145ebe3cba37b2d43aec/hermes_cli/web_routers/mcp.py#L180-L238) also uses it for delete and test, and for [enable and tools](https://github.com/NousResearch/hermes-agent/blob/c4cdf6b0daeb7633e4b3145ebe3cba37b2d43aec/hermes_cli/web_routers/mcp.py#L426-L446). The tools path is outside the original watched-route count. Preserve single-segment name restrictions on the client.
- **MCP catalogue.** Both [stable](https://github.com/NousResearch/hermes-agent/blob/d8778557d325ba4ad5c7da02ec9717c7e7b72e66/hermes_cli/web_routers/mcp.py#L449-L462) and [main](https://github.com/NousResearch/hermes-agent/blob/c4cdf6b0daeb7633e4b3145ebe3cba37b2d43aec/hermes_cli/web_routers/mcp.py#L466-L479) retain the paths, but the GET returns an empty list and installation returns HTTP 410. Four install request fields disappeared. Manual server creation still has its own route and needs its own review.
- **Kanban.** [Comment author](https://github.com/NousResearch/hermes-agent/blob/c4cdf6b0daeb7633e4b3145ebe3cba37b2d43aec/plugins/kanban/dashboard/plugin_api.py#L884-L895) is optional. The [attribution helper](https://github.com/NousResearch/hermes-agent/blob/c4cdf6b0daeb7633e4b3145ebe3cba37b2d43aec/plugins/kanban/dashboard/plugin_api.py#L56-L85) prioritizes a verified personal login.
- **Pool fields.** The ten remaining field changes are relocations. The [package export](https://github.com/NousResearch/hermes-agent/blob/c4cdf6b0daeb7633e4b3145ebe3cba37b2d43aec/agent/credential_pool/__init__.py#L34) points to the [entries module](https://github.com/NousResearch/hermes-agent/blob/c4cdf6b0daeb7633e4b3145ebe3cba37b2d43aec/agent/credential_pool/entries.py#L152). Ten declaration fingerprints match the old baseline. This does not imply equivalent persistence or refresh behavior.

## What changes in Signal Grove beta.21

- Scheduled job review checks the original schema path first. A missing GET route (404 or 405) or a recognizable [Hermes dashboard shell](https://github.com/NousResearch/hermes-agent/blob/c4cdf6b0daeb7633e4b3145ebe3cba37b2d43aec/web/index.html) permits one read of the new path under the same dashboard prefix. Both reads use the same management sign-in. Redirects, other HTML, authentication failures, rate limits, server errors and invalid JSON stop discovery. The app checks the schema again before the existing single creation request.
- An empty MCP catalogue still leads to manual setup. The app rechecks the catalogue before installation and handles retirement. Slash-containing server names stay display-only. No management write has been added.
- The Android client keeps the existing Kanban comment payload. A requested display name cannot establish who wrote a comment. The credential field relocation does not change how a phone stores its sign-in.

[Client discovery](../../app/src/main/java/org/hermesmobile/app/network/ManagementClient.kt) · [Regression tests](../../app/src/test/java/org/hermesmobile/app/CronCreationTest.kt)

## What needs review before upstream acceptance

The November baseline requires a person to review changed handler syntax trees. The largest groups on the inspected main revision include the credential pool (74 keys), OAuth routes (24), environment configuration (22), the gateway API (21) and Kanban storage (21). For each revision check authorization, profile scoping, request validation, response shapes and side effects before accepting a changed handler. Verify moved persistence paths and any new imports separately. The checker still returns the full before and after findings, including missing handlers. No approved baseline has been replaced.

## Reproduction

Use separate report paths in private scratch. The [upstream path tests](../../scripts/tests/test_hermes_upstream_paths.py) verify required files, digest changes, ambiguous routes, record moves, and the retained catalog-removal signal.

```sh
python -B scripts/check_hermes_contract.py --ref d8778557d325ba4ad5c7da02ec9717c7e7b72e66 --source-cache "$work/public-source-cache" --output "$work/stable.json"
python -B scripts/check_hermes_contract.py --ref c4cdf6b0daeb7633e4b3145ebe3cba37b2d43aec --source-cache "$work/public-source-cache" --output "$work/main.json"
```

Run each command independently. Read `inspected_management_delta` alongside `mobile_relevant_changes`. The classification leaves every underlying drift finding and the release gate intact. Exit 3 means the inspection could not complete. Neither source inspection proves live compatibility with a deployed gateway.
