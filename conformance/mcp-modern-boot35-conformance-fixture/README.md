# External Official MCP `2026-07-28` Conformance Fixture

This loopback-only Spring Boot `3.5.16` harness runs `mcp-modern-boot35-starter` (`0.1.0-SNAPSHOT`) against the official external **`@modelcontextprotocol/conformance@0.2.0`** test runner on the **`2026-07-28`** wire specification without overriding any Spring Boot `3.5.16` parent BOM core versions.

## Safety Boundary
- Bound strictly to `127.0.0.1` (`server.address: 127.0.0.1`) and enforced at startup by `ConformanceFixtureApplication.LoopbackOnlyGuard` (fails fast with `IllegalStateException` if configured to wildcard or non-loopback).
- Intended exclusively for local and CI protocol conformance verification; not a production server template.

## Covered Official `2026-07-28` Server Scenarios (11/11 Passing)
Executed via `conformance/run-official-conformance.sh` with `--spec-version 2026-07-28`:
1. `server-stateless` (`25/25` checks: `_meta` validation, HTTP `400` on missing `_meta`/protocolVersion/clientCapabilities, optional `clientInfo`, `server/discover`, `serverInfo`, capability matching, `-32022` unsupported version, `-32020` header mismatch, `-32021` missing required client capability with HTTP `400`, HTTP `404` / `-32601` for removed legacy methods `initialize`/`ping`/`logging/setLevel`/`resources/subscribe`/`resources/unsubscribe`, stream purity with `IncompleteResult` only, no unsolicited logs without `_meta.../logLevel`, JSON-RPC `id` preservation)
2. `tools-list` (`4/4` checks including `wire-schema-valid`)
3. `tools-call-simple-text` (`2/2` checks)
4. `tools-call-image` (`2/2` checks)
5. `tools-call-audio` (`2/2` checks)
6. `tools-call-embedded-resource` (`2/2` checks)
7. `tools-call-mixed-content` (`2/2` checks)
8. `tools-call-error` (`2/2` checks)
9. `tools-call-with-progress` (`2/2` checks)
10. `server-sse-multiple-streams` (`1/1` check)
11. `dns-rebinding-protection` (`2/2` checks: non-localhost `Host`/`Origin` rejected, valid localhost accepted)

## Explicit Scope Boundaries (Not Covered by This Harness)
- **Non-tool MCP server features**: `resources-*`, `prompts-*`, `completion-complete`, `caching`, and optional `tasks-*` extensions are out of scope because `mcp-modern-boot35-starter` is a tools-focused Starter.
- **MRTR (`input-required-result-*`) conformance fixture scenarios**: Not yet wired into this conformance fixture (Starter-level multi-node stateless MRTR continuation and tamper/hijack rejection are currently verified by `McpModernStarterMultiNodeAndShutdownRealHttpTest`).
- **Pending upstream runner scenarios**: `json-schema-2020-12`, `http-header-validation`, and `http-custom-header-server-validation` are marked `pending` in `@modelcontextprotocol/conformance@0.2.0` and not scored.

## Reproducible Verification

Requires JDK 17, Maven 3.8+, and Node.js 22+:

```bash
mvn -f starter/mcp-modern-boot35-starter/pom.xml -B install
bash conformance/run-official-conformance.sh
```
