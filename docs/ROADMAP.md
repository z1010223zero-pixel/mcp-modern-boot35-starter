# Roadmap

This project follows a strict gate-driven progression. Do **not** expand into multi-module Starter development until M0 passes all Go/No-Go criteria and independent review.

## M0: Compatibility & Migration Feasibility PoC (Completed — Go Approved `2026-12-28`)

- [x] **M0 Day 1 — `poc/host-a-vanilla`**
  - Vanilla Spring Boot `3.5.16` + Java 17 + `mcp-core:2.2.1` + `mcp-json-jackson2:2.2.1` (zero Boot BOM overrides).
  - Real HTTP verification (JDK `HttpClient` against embedded Tomcat `10.1.55`) covering auth, Origin validation, `server/discover`, JSON `tools/call`, strict JSON integral `id`/`code` assertions + negative type-mismatch checks (`DOT-001`), gate-latched incremental SSE progress streaming (`DOT-002`), and bounded active-before-disconnect + bounded task cleanup (`DOT-003`).
- [x] **M0 Day 2 — `poc/host-b-spring-ai-11`**
  - Spring Boot `3.5.16` + Spring AI `1.1.8` host with untouched `@Tool` / `@ToolParam`, `MethodToolCallbackProvider`, `@Transactional`, and `@PreAuthorize`.
  - Verified Path B1 (structural JSON Schema fidelity against `ToolCallback` baseline (`DOT-004`), fail-fast duplicate tool detection across providers (`DOT-005`), AOP security/tx preservation; 5/5 tests passing) and documented Path B2 root-cause incompatibility (`NoClassDefFoundError: io/modelcontextprotocol/json/jackson/JacksonMcpJsonMapper`).
- [x] **M0 Day 3 — Security Boundaries & Graceful Shutdown (`HostADay3VerificationTest`)**
  - Verified explicit shared-key `HmacRequestStateCodec` cross-instance resume, wrong-key/tamper/principal/tenant/TTL rejection (`open(...) == null`), and non-confidentiality (plaintext Base64URL payload).
  - Verified real embedded Tomcat `10.1.55` graceful shutdown (`server.shutdown=graceful`) while an SSE stream is actively in-flight, confirming `step-2` + final JSON-RPC result delivery before clean context exit.
- [x] **M0 Go / No-Go Gate (Go Approved `2026-12-28`)**
  - All M0 PoC criteria verified in sandbox, CI (`52302730625`), and Dot audits (`DOT-001`..`DOT-006`, Issue `#1` `VERIFIED`; `DOT-007` PARTIAL fix committed as `READY_FOR_REVIEW`); explicit maintainer Go sign-off recorded on `2026-12-28`.

### M0 Go / No-Go Gate Criteria
- **Go**: Both Host A and Host B (Path B1) pass without overriding Boot 3.5.16's core BOM (`tomcat-embed-core`, `reactor-core`, `jackson-databind`), without breaking existing `@Tool` schema, AOP transactions, or security checks, and Day 3 security + graceful-shutdown checks pass independent review.
- **No-Go**: If compatibility requires upgrading the host to Tomcat 11 / Servlet 6.1 or overriding large portions of Boot 3.5's BOM, stop Starter development and pivot to a standalone sidecar/gateway or Boot 3.5 → 4.x migration reference.

## M1: Minimal Production-Grade Starter (Completed — All Dot Audits Verified)

- [x] Auto-configuration under `mcp.modern.server.*` (`starter/mcp-modern-boot35-starter`, `McpModernServerAutoConfiguration`, `ServletRegistrationBean` with `asyncSupported=true`, `SmartLifecycle` graceful shutdown hook)
- [x] Explicit opt-in tool registration + optional Spring AI `1.1.x` `@Tool` bridge (`mcp.modern.server.spring-ai.bridge-enabled=true`, fail-fast duplicate detection, `McpToolErrorMapper` SPI + `DefaultMcpToolErrorMapper`)
- [x] Secure defaults (Origin/Host validation, fail-fast shared HMAC secret `>=32` bytes unless dev-only `allow-ephemeral-key=true`, execution-time `SecurityContext` propagation, `McpSyncStreamingGuard` bounded timeout + `Future.cancel(true)`)
- [x] Standalone packaged-JAR minimal consumer smoke test (`starter/mcp-modern-boot35-consumer-smoke`) verifying end-to-end real HTTP and zero Boot `3.5.16` BOM override without optional `spring-security` / `spring-ai` dependencies
- [x] Starter-level multi-node HTTP MRTR continuation & real Spring Boot container graceful shutdown under active in-flight SSE (`McpModernStarterMultiNodeAndShutdownRealHttpTest`, `SmartLifecycle` phase `0` stopping after Tomcat drain)
- [x] Optional Micrometer `Observation` integration (`McpModernObservationAutoConfiguration`, `McpModernObservationFilter`, `McpModernToolObservationCustomizer`, `McpModernToolCustomizer` SPI; strictly allowlisted low-cardinality tags, zero PII/argument capture, async SSE lifecycle, `mcp.modern.server.observation.enabled`, verified by `McpModernObservationRealHttpTest`)
- [x] Packaged Spring Boot configuration metadata (`META-INF/spring-configuration-metadata.json` covering all 15 `mcp.modern.server.*` properties, verified against `McpModernServerProperties` defaults in `mcp-modern-boot35-consumer-smoke`)
- [x] Independent audit by Dot on `starter/mcp-modern-boot35-starter` (`DOT-008`..`DOT-016` & Issues `#2`/`#3` all `VERIFIED` / `CLOSED` as of `origin/dot-audit@d9f10ec5da0d15066b44f7602cb323bb35df1c01`)

## M2: Conformance & Release Readiness (In Progress)

- [x] Starter-level internal MCP `2026-07-28` protocol integration & official `McpClient.sync` interoperability test suite (`McpModernProtocolConformanceRealHttpTest` `4/4`: official client `discover`/`tools/list`/JSON `tools/call`/gate-latched SSE progress/business error/unlisted tool, real HTTP host-enforced `401`/`403` Origin/`421` raw-TCP Host/`405` GET+DELETE/same-request `Content-Type: application/json` (`200`) vs `text/plain` (`415`), strict zero-coercion JSON-RPC error envelopes with independent literals `-32700`/`-32020`/`-32601` (`404`)/`-32602`/`-32022`/`isError=true`, and 6 negative verifier controls; `DOT-017` `VERIFIED` in `origin/dot-audit@7cbea9e921732758eee17c95edc2de8da588da6a`; does not replace external official conformance runner)
- [x] End-to-end post-migration synthetic demo on a Spring Boot 3.5 application (`examples/order-service-migration-demo`: Spring Boot `3.5.16` + Spring AI `1.1.8` `@Tool`/`@ToolParam` + `@PreAuthorize` + `@Transactional` H2 JDBC + existing `/api/orders` REST API + `McpToolErrorMapper` allowlist + `McpSyncStreamingGuard` + native SSE progress streaming + Micrometer `Observation` data minimization + loopback-only safe defaults & fail-fast `OrderDemoStartupGuard`; `DOT-018` & post-migration synthetic scope `VERIFIED` by Dot in `origin/dot-audit@5be3c47e0c60e946a729f68ee55269458aeee4d7` with CI `52473880440` `success`)
- [x] Official external MCP `2026-07-28` Conformance Test Runner verification against the Starter (`conformance/mcp-modern-boot35-conformance-fixture` + `conformance/run-official-conformance.sh` + `conformance/verify_conformance_results.py`: loopback-only Spring Boot `3.5.16` harness running `@modelcontextprotocol/conformance@0.2.0` with `--spec-version 2026-07-28`; `11/11` applicable core server scenarios passing — `46` passed checks, `0` failed, `0` warnings, `5` `SKIPPED` subscription checks, `1` `INFO` on `server-sse-multiple-streams` JSON response, `CONFORMANCE_FIXTURE_BOM_OK`, `RECEIPT_VERIFY_OK`; `DOT-019` & `DOT-020` `VERIFIED` in `origin/dot-audit@4bbc80376a93f530b4fb3f2deee6eb5ebafcd6d1` with CI `52515404357` `success` + uploaded artifact `18143065179`; non-tool features `resources`/`prompts`/`completion`/`caching`/`tasks` are out-of-scope for this tools-focused Starter, and `input-required-result-*` MRTR fixture scenarios remain a follow-up; Starter-level real concurrent multi-SSE stream isolation & mid-stream sibling disconnect resilience verified in `McpModernConcurrentMultiSseRealHttpTest` `2/2`)
- [x] Release readiness checklist documented (`docs/RELEASE_CHECKLIST.md`: all `DOT-001`..`DOT-020` & Issues `#1`..`#3` `VERIFIED`/`CLOSED` on snapshot; release itself remains **BLOCKED** pending explicit human maintainer decisions on Maven Central `groupId`/license/POM metadata/sources+javadoc/signing & explicit release approval — zero automatic publishing)
