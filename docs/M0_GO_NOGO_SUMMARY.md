# M0 Go / No-Go Evidence Summary

**Current Gate Status**: **PENDING INDEPENDENT REVIEW** (M1 Starter multi-module development remains blocked until Dot independently reviews this evidence and records an explicit Go/No-Go decision on `dot-audit/DOT-REVIEW.md`).

## 1. Go / No-Go Criteria Evaluation (Observed Evidence)

| Gate Criterion | Evidence | Status |
| :--- | :--- | :--- |
| **Zero Spring Boot `3.5.16` Parent BOM Overrides** | Verified in CI (`.github/workflows/m0-verify.yml` BOM integrity check) and committed trees (`poc/host-a-vanilla/dependency-tree.txt`, `poc/host-b-spring-ai-11/dependency-tree.txt`): `tomcat-embed-core:10.1.55`, `spring-webmvc/aop/jdbc/tx:6.2.19`, `spring-security:6.5.11`, `reactor-core:3.7.19`, `jackson-databind:2.21.4` remain intact alongside `mcp-core:2.2.1` + `mcp-json-jackson2:2.2.1`. | Verified in sandbox & CI |
| **Host A (`poc/host-a-vanilla`) Real HTTP & Official Client Interop** | `13/13` tests passing (`HostARealHttpIntegrationTest` 7, `HostADay3VerificationTest` 5, `HostAModernClientInteropTest` 1): Spring Security `401`, Origin `403`, strict JSON integral `id`/`error.code` + negative type-mismatch (`DOT-001`), gate-latched incremental SSE (`DOT-002`), bounded disconnect + task cleanup (`DOT-003`), shared-key `HmacRequestStateCodec` boundaries, Tomcat `10.1.55` graceful drain (`DOT-006`) + forced `400ms` shutdown phase timeout, and official `McpClient.sync` interop. | Verified in sandbox & CI (`52279242102`) |
| **Host B (`poc/host-b-spring-ai-11`) Path B1 Spring AI `1.1.8` Bridge** | `9/9` tests passing (`HostBRealHttpIntegrationTest` 6, `HostBErrorContractHttpTest` 1, `HostBComplexSchemaHttpTest` 1, `HostBDuplicateProviderStartupTest` 1): untouched `OrderToolService`, full `JsonNode` tree schema parity + negative `additionalProperties` mutation (`DOT-004`), complex nested `record`/`enum`/`List<String>`/optional `@ToolParam(required = false)` parity + real HTTP `tools/call`, fail-fast duplicate tool detection both in unit and full Spring Boot startup (`DOT-005`), `@PreAuthorize` & `@Transactional` commit/rollback, and stabilized sanitized public error contract with decoupled literals + full-envelope checks (Issue `#1`). | Verified in sandbox (`9/9`); CI pending for `HostBDuplicateProviderStartupTest` |
| **Host B Path B2 Conflict Reproducibility** | `mvn -B -Plegacy-mcp-coexistence test` deterministically reproduces `NoClassDefFoundError: io/modelcontextprotocol/json/jackson/JacksonMcpJsonMapper` against `spring-ai-starter-mcp-server-webmvc:1.1.8` in CI (`52279242102`), confirming Path B1 is the supported migration route. | Verified in sandbox & CI (`52279242102`) |
| **Independent Audit Findings (`DOT-001`..`DOT-006`, Issue `#1`)** | All 7 tracked findings marked `VERIFIED` by Dot in `origin/dot-audit@d0d7a95ff7dae47fe9e9d628d559d9df7267b92d`; `0` open GitHub Issues. | All prior findings verified; awaiting Dot review of latest M0 tests & Go/No-Go sign-off |

## 2. Known Caveats & Non-Goals Deferred to M1 / M2

1. **Sync streaming thread cancellation**: Abrupt client disconnect leaves the server healthy and bounded tasks complete cleanly, but `mcp-core:2.2.1` does not automatically interrupt synchronous streaming handler threads. M1 Starter must enforce explicit timeout/cancellation guards.
2. **HMAC state signing is integrity-only**: `HmacRequestStateCodec` uses Base64URL plaintext + HMAC; callers must never store secrets in `requestState`, and M1 Starter must fail fast if no shared key is configured in non-dev profiles.
3. **Explicitly unverified in M0 (deferred to M1/M2)**:
   - Real multi-node HTTP multi-round-trip (MRTR) continuation, dual-key rotation, and external replay deduplication.
   - Official MCP `2026-07-28` server Conformance Test Suite execution against the Starter.
   - Configurable Starter-level error-mapper SPI and Micrometer `Observation` integration.
