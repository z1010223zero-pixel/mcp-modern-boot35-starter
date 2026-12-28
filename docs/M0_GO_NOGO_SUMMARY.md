# M0 Go / No-Go Evidence Summary

**Current Gate Status**: **CONDITIONAL PoC PASS (Awaiting Explicit Maintainer Go/No-Go Sign-Off)** — In `origin/dot-audit@c720058df32a04df896781f764acaf4642d11bec` (审核记录 007, CI `52282819991`), Dot confirmed Host A + Host B (Path B1) technical feasibility PoC passed within the verified scope, while noting that M1 Starter multi-module development remains blocked until remaining full-gate items or explicit maintainer milestone adjustments are confirmed.

## 1. Go / No-Go Criteria Evaluation (Observed Evidence)

| Gate Criterion | Evidence | Status |
| :--- | :--- | :--- |
| **Zero Spring Boot `3.5.16` Parent BOM Overrides** | Verified in CI (`.github/workflows/m0-verify.yml` now checks both Host A and Host B Path B1 for `tomcat-embed-core:10.1.55`, `spring-webmvc:6.2.19`, `spring-security-core:6.5.11`, `reactor-core:3.7.19`, `jackson-databind:2.21.4`) and committed trees (`poc/host-a-vanilla/dependency-tree.txt`, `poc/host-b-spring-ai-11/dependency-tree.txt`). | Verified in sandbox & CI |
| **Host A (`poc/host-a-vanilla`) Real HTTP, Official Client Interop & 2-Node MRTR** | `14/14` tests passing (`HostARealHttpIntegrationTest` 7, `HostADay3VerificationTest` 5, `HostAModernClientInteropTest` 1, `HostAMultiNodeMrtrHttpTest` 1): Spring Security `401`, Origin `403`, strict JSON integral `id`/`error.code` + negative type-mismatch (`DOT-001`), gate-latched incremental SSE (`DOT-002`), bounded disconnect + task cleanup (`DOT-003`), shared-key `HmacRequestStateCodec` boundaries, Tomcat `10.1.55` graceful drain + forced `400ms` shutdown timeout (`DOT-006`), official `McpClient.sync` interop, plus real 2-node embedded Tomcat HTTP MRTR continuation with cross-principal hijack and tamper rejection (`HTTP 400`, `-32602`). | `13/13` verified by Dot (`52282819991`); `HostAMultiNodeMrtrHttpTest` verified in sandbox (`14/14`), awaiting CI & Dot review |
| **Host B (`poc/host-b-spring-ai-11`) Path B1 Spring AI `1.1.8` Bridge** | `9/9` tests passing (`HostBRealHttpIntegrationTest` 6, `HostBErrorContractHttpTest` 1, `HostBComplexSchemaHttpTest` 1, `HostBDuplicateProviderStartupTest` 1): untouched `OrderToolService`, full `JsonNode` tree schema parity + negative `additionalProperties` mutation + complex nested `record`/`enum`/`List<String>`/optional `@ToolParam(required = false)` parity & real HTTP `tools/call` (`DOT-004`), fail-fast duplicate tool detection in both unit and full Spring Boot startup (`DOT-005`), `@PreAuthorize` & `@Transactional` commit/rollback, and stabilized sanitized public error contract with decoupled literals + full-envelope checks (Issue `#1`). | Verified in sandbox, CI (`52282819991`), & Dot 审核记录 007 |
| **Host B Path B2 Conflict Reproducibility** | `mvn -B -Plegacy-mcp-coexistence test` deterministically reproduces `NoClassDefFoundError: io/modelcontextprotocol/json/jackson/JacksonMcpJsonMapper` against `spring-ai-starter-mcp-server-webmvc:1.1.8` in CI (`52282819991`), confirming Path B2 is **incompatible** and Path B1 is the supported migration route. | Verified in sandbox, CI (`52282819991`), & Dot 审核记录 007 |
| **Independent Audit Findings (`DOT-001`..`DOT-006`, Issue `#1`)** | All 7 tracked findings marked `VERIFIED` by Dot in `origin/dot-audit@c720058df32a04df896781f764acaf4642d11bec` (`DOT-004`/`DOT-005`/`DOT-006` expanded verifications recorded); `0` open GitHub Issues. | Verified; awaiting CI & Dot review of 2-node MRTR + expanded BOM check, and maintainer M1 sign-off |

## 2. Known Caveats & Non-Goals Deferred to M1 / M2

1. **Sync streaming thread cancellation**: Abrupt client disconnect leaves the server healthy and bounded tasks complete cleanly, but `mcp-core:2.2.1` does not automatically interrupt synchronous streaming handler threads. M1 Starter must enforce explicit timeout/cancellation guards.
2. **HMAC state signing is integrity-only**: `HmacRequestStateCodec` uses Base64URL plaintext + HMAC; callers must never store secrets in `requestState`, and M1 Starter must fail fast if no shared key is configured in non-dev profiles.
3. **Explicitly unverified in M0 (deferred to M1/M2)**:
   - Business-level idempotency / external replay deduplication and dual-key HMAC rotation for MRTR.
   - Official MCP `2026-07-28` server Conformance Test Suite execution against the Starter.
   - Configurable Starter-level error-mapper SPI and Micrometer `Observation` integration.
