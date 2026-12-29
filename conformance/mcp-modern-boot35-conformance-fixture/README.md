# External Official MCP `2026-07-28` Conformance Fixture

This loopback-only Spring Boot `3.5.16` harness runs `mcp-modern-boot35-starter` (`0.1.0-SNAPSHOT`) against the official external **`@modelcontextprotocol/conformance@0.2.0`** test runner on the **`2026-07-28`** wire specification without overriding any Spring Boot `3.5.16` parent BOM core versions.

## Safety & Receipt Integrity (`DOT-019`, `DOT-020`)
- Bound strictly to `127.0.0.1` (`server.address: 127.0.0.1`) and enforced at startup by `ConformanceFixtureApplication.LoopbackOnlyGuard` (fails fast with `IllegalStateException` if configured to wildcard or non-loopback).
- **Exclusive per-run output directory**: `conformance/run-official-conformance.sh` never clears or deletes `CONFORMANCE_OUTPUT_DIR`; it rejects dangerous system/home/file paths and existing `CONFORMANCE_RUN_DIR` conflicts, and allocates a fresh `run-<RUN_ID>-XXXXXX` subdirectory so caller files remain untouched. (Note: Maven `target/` build outputs remain shared within a single checkout, so invoke the script serially per checkout or isolate the working copy for parallel runs.)
- **Process- and identity-bound readiness**: Defaults to an ephemeral free loopback port and passes a unique per-run `--mcp.modern.server.server-name=mcp-modern-boot35-conformance-<RUN_ID>`, verifying `kill -0` on the spawned child JVM and exact `_meta['io.modelcontextprotocol/serverInfo'].name` match via `POST /mcp` (`server/discover`) before running any scenario.
- **Strict raw `checks.json`, explicit `SKIPPED`/`INFO` allowlists & runner exit-code receipt**: `conformance/verify_conformance_results.py` parses every scenario's raw `checks.json` together with `scenario-exit-codes.json`, enforces all 80 exact required passing check IDs/counts across the 24 scenarios (rejecting any scenario with no contract defined), rejects any `FAILURE`, `WARNING`, `passed == 0`, non-allowlisted `SKIPPED`/`INFO` check ID, or non-zero runner exit code (even if `checks.json` looks complete), and records per-scenario `runner_exit_code`, overall `verdict`, runner version, and resolved `mcp-modern-boot35-starter-*.jar` SHA-256 in `conformance-receipt.json` (uploaded alongside raw `checks.json` in CI).
- Intended exclusively for local and CI protocol conformance verification; not a production server template.

## Covered Official `2026-07-28` Server Scenarios (24/24 Passing)
Executed via `conformance/run-official-conformance.sh` with `--spec-version 2026-07-28` (`80` passed checks, `0` failed, `0` warnings, `5` skipped subscription checks, `1` info):

### Core Stateless & Tools Scenarios (11/11 — `46` passed, `5` skipped, `1` info)
1. `server-stateless` (`25/25` scored checks + `5` `SKIPPED` subscription checks because this tools-focused fixture does not expose `subscriptions/listen`: `_meta` validation, HTTP `400` on missing `_meta`/protocolVersion/clientCapabilities, optional `clientInfo`, `server/discover`, `serverInfo`, capability matching, `-32022` unsupported version, `-32020` header mismatch, `-32021` missing required client capability with HTTP `400`, HTTP `404` / `-32601` for removed legacy methods `initialize`/`ping`/`logging/setLevel`/`resources/subscribe`/`resources/unsubscribe`, stream purity with `IncompleteResult` only, no unsolicited logs without `_meta.../logLevel`, JSON-RPC `id` preservation)
2. `tools-list` (`4/4` checks including `wire-schema-valid`)
3. `tools-call-simple-text` (`2/2` checks)
4. `tools-call-image` (`2/2` checks)
5. `tools-call-audio` (`2/2` checks)
6. `tools-call-embedded-resource` (`2/2` checks)
7. `tools-call-mixed-content` (`2/2` checks)
8. `tools-call-error` (`2/2` checks)
9. `tools-call-with-progress` (`2/2` checks)
10. `server-sse-multiple-streams` (`1/1` passed check `server-accepts-multiple-post-streams` + `1` `INFO` noting JSON responses because SSE streams are optional for non-streaming calls)
11. `dns-rebinding-protection` (`2/2` checks: non-localhost `Host`/`Origin` rejected, valid localhost accepted)

### MRTR / `InputRequiredResult` Scenarios (13/13 — `34` passed, `0` skipped, `0` info)
12. `input-required-result-basic-elicitation` (`3/3` checks)
13. `input-required-result-basic-sampling` (`3/3` checks)
14. `input-required-result-basic-list-roots` (`3/3` checks)
15. `input-required-result-request-state` (`3/3` checks)
16. `input-required-result-multiple-input-requests` (`3/3` checks)
17. `input-required-result-multi-round` (`4/4` checks)
18. `input-required-result-missing-input-response` (`2/2` checks)
19. `input-required-result-result-type` (`2/2` checks)
20. `input-required-result-unsupported-methods` (`2/2` checks)
21. `input-required-result-tampered-state` (`2/2` checks)
22. `input-required-result-capability-check` (`2/2` checks)
23. `input-required-result-ignore-extra-params` (`2/2` checks)
24. `input-required-result-validate-input` (`3/3` checks)

## Explicit Scope Boundaries (Not Covered by This Harness)
- **Non-tool MCP server features**: `resources-*`, `prompts-*`, `completion-complete`, `caching`, `input-required-result-non-tool-request` (`prompts/get`), and optional `tasks-*` extensions are out of scope because `mcp-modern-boot35-starter` is a tools-focused Starter.
- **Pending upstream runner scenarios**: `json-schema-2020-12`, `http-header-validation`, and `http-custom-header-server-validation` are marked `pending` in `@modelcontextprotocol/conformance@0.2.0` and not scored.

## Reproducible Verification

Requires JDK 17, Maven 3.8+, and Node.js 22+:

```bash
mvn -f starter/mcp-modern-boot35-starter/pom.xml -B install
python3 conformance/test_conformance_harness.py
bash conformance/run-official-conformance.sh
```
