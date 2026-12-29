# mcp-modern-boot35-starter

Stateless **MCP `2026-07-28` ("Modern")** compatibility exploration and future Spring Boot Starter for **Spring Boot 3.5.x + Java 17+** enterprise applications.

## Problem Statement

- Official Spring AI `2.1+` supports the stateless **MCP `2026-07-28`** specification (`protocol: MODERN`), but requires **Spring Boot 4.x**.
- In `spring-projects/spring-ai#6954`, Spring maintainers confirmed they do not plan to backport MCP `2026-07-28` support to Spring Boot `3.5.x` / Spring AI `1.1.x`.
- While Spring Boot `3.5.x` OSS support ended on `2026-06-30` (`3.5.16` is the final OSS release), commercial support runs through `2032-06-30` and many production enterprise codebases cannot upgrade to Spring Boot 4.x / Spring Framework 7 / Jackson 3 immediately.

This project investigates and (pending M0 Go/No-Go gates) builds a migration-friendly path so existing Spring Boot `3.5.x` / Java `17+` services can adopt stateless MCP `2026-07-28` without forcing a host framework upgrade.

## Current Project Status (Honest Progress)

| Milestone | Scope | Status |
| :--- | :--- | :--- |
| **M0 Day 1 (`poc/host-a-vanilla`)** | Vanilla Spring Boot `3.5.16` + Java 17 + `mcp-core:2.2.1` + `mcp-json-jackson2:2.2.1` (no Boot BOM overrides); `DOT-001`/`DOT-002`/`DOT-003` verified by Dot + official `McpClient.sync` interop + 2-node HTTP MRTR continuation | **Implemented & verified in isolated sandbox (14/14 Host A tests passed; 13/13 verified in CI `52282819991`)** |
| **M0 Day 2 (`poc/host-b-spring-ai-11`)** | Spring Boot `3.5.16` + Spring AI `1.1.8` (`@Tool`/`ToolCallback`, `@Transactional`, `@PreAuthorize`) Path B1 bridge + `DOT-004`/`DOT-005`/Issue `#1` verified by Dot + complex `@ToolParam` schema parity + full-context duplicate provider startup test + reproducible Path B2 profile | **Path B1 verified (9/9 tests passed); Path B2 conflict reproducible via `-Plegacy-mcp-coexistence`** |
| **M0 Day 3 (`HostADay3VerificationTest`)** | Explicit shared-key `HmacRequestStateCodec` security boundaries + real Tomcat `10.1.55` graceful & forced-timeout shutdown under active in-flight SSE (`DOT-006` verified by Dot) | **Implemented & verified in isolated sandbox (5/5 tests passed)** |
| **M1 (Starter — `starter/mcp-modern-boot35-starter` & `starter/mcp-modern-boot35-consumer-smoke`)** | `mcp.modern.server.*` auto-configuration + Spring Boot configuration metadata (`META-INF/spring-configuration-metadata.json`), fail-fast HMAC/duplicate-tool startup guards, opt-in bounded `McpSyncStreamingGuard` (overload rejection, queued timeout reclamation & shutdown cancellation, single-sample `SecurityContext` snapshot & cleanup), `McpToolErrorMapper` SPI, opt-in Spring AI `1.1.8` `@Tool` bridge, optional Micrometer `Observation` integration (`McpModernObservationAutoConfiguration`, sanitized low-cardinality tags & error categories, async SSE & disconnect lifecycle), standalone consumer JAR smoke test without optional deps, and Starter-level multi-node MRTR + real container graceful shutdown tests | **Completed — verified in isolated sandbox & CI `52439469448` (`58/58` pass, `BOM_VERIFY_OK`; `DOT-008`..`DOT-016` & Issues `#2`/`#3` all `VERIFIED` / `CLOSED` by Dot)** |
| **M2 (Conformance & Release)** | Starter-level internal MCP `2026-07-28` protocol integration & official `McpClient.sync` interop suite (`McpModernProtocolConformanceRealHttpTest` `4/4`, `DOT-017` `VERIFIED`), post-migration synthetic Spring Boot 3.5 demo (`examples/order-service-migration-demo` `5/5`, `BOM_VERIFY_OK`, `DOT-018` `READY_FOR_REVIEW`), official external conformance runner, & release checklist | **In progress — Starter internal protocol suite (`4/4`, `DOT-017` `VERIFIED`) & post-migration demo (`VERIFIED` in `origin/dot-audit@d703c027468a3e67b503993b3d5d76ba1cd25bbe`, CI `52467415955` `66/66` `success`; `DOT-018` loopback-only safe defaults `5/5` verified in isolated sandbox, `READY_FOR_REVIEW`); external official conformance runner & release checklist pending** |

> Note: `starter/mcp-modern-boot35-starter` (`0.1.0-SNAPSHOT`) is bootstrapped in-repo following M0 Go sign-off (`2026-12-28`). No artifact has been released or published to Maven Central.

## Verified Dependency Matrix (Zero Boot BOM Overrides)

Without overriding Spring Boot `3.5.16`'s parent BOM:

- **JDK**: `17` (`OpenJDK 17.0.21.1` in isolated test environment)
- **Spring Boot**: `3.5.16`
- **Tomcat / Servlet**: `tomcat-embed-core:10.1.55` (Jakarta Servlet 6.0; `mcp-core:2.2.1` compiles against `provided` Servlet 6.1)
- **Spring Framework / WebMVC / AOP / JDBC / TX**: `6.2.19`
- **Spring Security**: `6.5.11`
- **Project Reactor**: `reactor-core:3.7.19` (`reactor-bom:2024.0.18`; `mcp-core:2.2.1` declares `3.9.0`)
- **Jackson 2**: `jackson-databind:2.21.4`, `jackson-annotations:2.21`
- **JSpecify**: `1.0.0` (`mcp-core:2.2.1` declares `1.0.1`)
- **MCP Java SDK**: `io.modelcontextprotocol.sdk:mcp-core:2.2.1` + `io.modelcontextprotocol.sdk:mcp-json-jackson2:2.2.1`
- **JSON Schema Validator**: `com.networknt:json-schema-validator:2.0.8`
- **Spring AI (Host B only)**: `org.springframework.ai:spring-ai-model:1.1.8` (`spring-ai-commons:1.1.8`), `h2:2.3.232`, `HikariCP:6.3.3`

Full resolved dependency trees:
- `poc/host-a-vanilla/dependency-tree.txt`
- `poc/host-b-spring-ai-11/dependency-tree.txt`

## Reproducible Verification

Run inside an isolated environment with JDK 17 and Maven 3.8+:

```bash
cd poc/host-a-vanilla && mvn -B test
cd ../host-b-spring-ai-11 && mvn -B test
# Reproducible Path B2 conflict probe (expected failure: NoClassDefFoundError on JacksonMcpJsonMapper)
cd ../host-b-spring-ai-11 && mvn -B -Plegacy-mcp-coexistence test
# M1 Starter real HTTP, startup guard, and opt-in Spring AI 1.1.8 bridge tests + local JAR install
cd ../../starter/mcp-modern-boot35-starter && mvn -B install
# Standalone consumer smoke test consuming packaged Starter JAR without optional Spring Security / Spring AI
cd ../mcp-modern-boot35-consumer-smoke && mvn -B test
# M2 realistic Spring Boot 3.5.16 + Spring AI 1.1.8 migration demo (REST + JDBC + Security + Observation + MCP 2026-07-28)
cd ../../examples/order-service-migration-demo && mvn -B test
```

GitHub Actions CI (`.github/workflows/m0-verify.yml`) runs all M0 and M1 checks (including the standalone packaged-JAR consumer smoke test) plus Spring Boot `3.5.16` BOM integrity assertions on every push to `main`.

Latest isolated sandbox results:
- `poc/host-a-vanilla`: `Tests run: 14, Failures: 0, Errors: 0, Skipped: 0` (`HostARealHttpIntegrationTest`: 7/7; `HostADay3VerificationTest`: 5/5 covering shared-key `HmacRequestStateCodec` boundaries, positive pre-shutdown probe + strict `503`/`ConnectException` drain-barrier Tomcat `10.1.55` graceful shutdown under an active SSE stream, stalled-stream `TimeoutException` negative self-check, slow-accepting-server `TIMED_OUT_INCONCLUSIVE` negative self-check, and forced shutdown timeout abort when an active SSE stream exceeds `timeout-per-shutdown-phase`; `HostAModernClientInteropTest`: 1/1 end-to-end interoperability using the official `McpClient.sync` + `HttpClientMcpTransport` client; `HostAMultiNodeMrtrHttpTest`: 1/1 real two-node embedded Tomcat HTTP MRTR continuation with cross-principal hijack and tamper rejection).
- `poc/host-b-spring-ai-11` (Path B1): `Tests run: 9, Failures: 0, Errors: 0, Skipped: 0` (`HostBRealHttpIntegrationTest`: 6/6 verifying full `JsonNode` tree schema equality against the original Spring AI `1.1.8` `ToolCallback` baseline + negative top-level `additionalProperties` mutation test, fail-fast startup rejection on duplicate tool names across multiple `ToolCallbackProvider`s, `@PreAuthorize` negative & positive enforcement, and `@Transactional` commit & rollback with sanitized public error contract; `HostBErrorContractHttpTest`: 1/1 verifying direct & 3-layer wrapped auth/business/internal exception mapping over real HTTP with decoupled literal expectations and full-envelope marker checks; `HostBComplexSchemaHttpTest`: 1/1 verifying nested `record`, `enum`, `List<String>`, and optional `@ToolParam(required = false)` full `JsonNode` tree parity + real HTTP `tools/call`; `HostBDuplicateProviderStartupTest`: 1/1 verifying full Spring Boot context startup failure when two `@Bean ToolCallbackProvider`s declare a colliding tool name).
- `poc/host-b-spring-ai-11` (Path B2 `-Plegacy-mcp-coexistence`): Fails Spring context startup as expected with `NoClassDefFoundError: io/modelcontextprotocol/json/jackson/JacksonMcpJsonMapper`.
- `starter/mcp-modern-boot35-starter` (M1 complete + M2 internal protocol suite in progress): `Tests run: 34, Failures: 0, Errors: 0, Skipped: 0` (`McpModernStarterRealHttpTest`: 2/2; `McpModernSpringAiBridgeRealHttpTest`: 2/2 with strict no-error/integral-`id`/real-array checks on opt-out + schema/security/tx/error parity on opt-in; `McpModernStarterSecurityAndStartupTest`: 4/4; `McpModernStarterConditionMatrixTest`: 3/3 verifying global disabled + bridge enabled clean Servlet boot & HTTP `404`, non-Servlet + bridge enabled clean boot, and default opt-out; `McpSyncStreamingGuardReliabilityRealHttpTest`: 6/6 verifying bounded zero-queue pool `STREAM_OVERLOADED` rejection & slot reclamation, cooperative cancel vs. uncooperative delayed exit distinction, async worker `@PreAuthorize` propagation, single-sample `SecurityContext` isolation (`DOT-015`) & `SecurityContextHolder` cleanup, and `destroy()` termination; `McpSyncStreamingGuardQueuedLifecycleRealHttpTest`: 2/2 verifying positive-capacity queue timeout slot reclamation + non-execution over real HTTP and `destroy()` explicit `STREAM_SHUTTING_DOWN` cancellation of drained queued tasks before business deadline; `McpModernStarterMultiNodeAndShutdownRealHttpTest`: 3/3 verifying two independent Starter-bootstrapped Tomcat nodes performing cross-node stateless MRTR continuation with exact HTTP `400` / `-32602` hijack & tamper rejection + zero resume-callback side effects (`DOT-011`), negative contract self-check, and real Spring Boot container graceful shutdown completing an active in-flight SSE stream after the Tomcat `503`/`ConnectException` drain barrier; `McpModernObservationRealHttpTest`: 8/8 verifying bounded low-cardinality Micrometer `Observation` tags, sanitized `McpModernObservationException` categories with zero PII/secret leakage (`DOT-012`), committed vs. uncommitted async timeout/error status fidelity & unstarted-stream `cancelled` cleanup (`DOT-013`), real `/mcp` pre-tool rejection + mid-stream SSE disconnect + subsequent request isolation, host-replaced filter deterministic detached cleanup (`DOT-016`), host-replaced `McpSyncToolRepository` compatibility, and disabled/absent-registry condition matrix; `McpModernProtocolConformanceRealHttpTest`: 4/4 verifying official `McpClient.sync` + `HttpClientMcpTransport` end-to-end interoperability (`server/discover`, `tools/list`, JSON `tools/call`, gate-latched real-time SSE progress, business `isError=true`, unlisted tool `McpException`), real HTTP transport security (host `SecurityFilterChain` `401`, `403` untrusted `Origin`, `421` untrusted `Host` via raw TCP `Socket`, `405` `GET`/`DELETE`, same-request `Content-Type: application/json` (`200`) vs `text/plain` (`415`)), strict zero-coercion JSON-RPC 2.0 error envelopes with independent numeric literals (`-32700`, `-32020`, `-32601` with HTTP `404`, `-32602`, `-32022`, and boolean `isError=true`), and 6 negative verifier controls (`DOT-017` `VERIFIED`)) + `BOM_VERIFY_OK`. Note: host applications own HTTP authentication (`SecurityFilterChain`), `McpSyncStreamingGuard` is an opt-in bounded helper with cooperative interruption (not automatic global timeout for unguarded tools), `McpModernProtocolConformanceRealHttpTest` is an internal protocol integration suite (not a substitute for the external official MCP Conformance Runner), and in Spring Boot `3.5.16` `micrometer-observation` is a mandatory compile-scope transitive of `spring-web:6.2.19` while the `ObservationRegistry` bean remains optional (dormant unless Actuator or a user bean registers one).
- `starter/mcp-modern-boot35-consumer-smoke` (standalone packaged JAR consumer): `Tests run: 5, Failures: 0, Errors: 0, Skipped: 0` (`ConsumerMinimalClasspathRealHttpTest`: confirms `SecurityContextHolder` and `ToolCallbackProvider` are absent from the consumer classpath, confirms `ObservationRegistry` and observation beans stay dormant without Actuator/user registry, opens the exact installed starter JAR via `CodeSource` to verify packaged `META-INF/spring-configuration-metadata.json` strictly matches all 15 `mcp.modern.server.*` types/defaults without JSON coercion + 4 negative verifier controls including 64-bit integer overflow `1L << 32`, verifies real HTTP `server/discover`, `tools/list`, `tools/call` with `principal=anonymous`, `McpSyncStreamingGuard` timeout & `DefaultMcpToolErrorMapper` sanitization without Spring Security, and `enabled=false` → HTTP `404`; resolved tree confirms exact Boot `3.5.16` `tomcat-embed-core:10.1.55`, `spring-webmvc:6.2.19`, `reactor-core:3.7.19`, `jackson-databind:2.21.4` with zero `spring-security`/`spring-ai` leakage).
- `examples/order-service-migration-demo` (M2 post-migration synthetic Spring Boot 3.5.16 demo): `Tests run: 5, Failures: 0, Errors: 0, Skipped: 0` (`OrderServiceMigrationDemoRealHttpTest`: verifies loopback-only `server.address: 127.0.0.1` configuration + live Tomcat `Connector` bind address, blank default `hmacSecret` with ephemeral key enabled only on loopback, and `OrderDemoStartupGuard` fail-fast `IllegalStateException` on non-loopback `0.0.0.0` startup (`DOT-018` `READY_FOR_REVIEW`), existing `/api/orders/{id}` REST API coexistence and host `SecurityFilterChain` `401` enforcement, official `McpClient.sync` `server/discover`/`tools/list`/bridged Spring AI `1.1.8` `@Tool` read & `@Transactional` JDBC write commit visible over REST + business-validation rollback verified in H2 + `@PreAuthorize("hasRole('ORDER_WRITE')")` `ACCESS_DENIED` with zero DB side effects, native Modern guarded async tool `audit_order_summary` via `McpSyncStreamingGuard` with `SecurityContext` propagation + native SSE progress streaming tool `stream_order_export`, and Micrometer `Observation` recording with zero argument/password leakage) + `BOM_VERIFY_OK`.

Known caveats & verified incompatibilities:
1. **Path B2 incompatibility (Legacy Spring AI 1.1 MCP starter coexistence)**: Keeping `spring-ai-starter-mcp-server-webmvc:1.1.8` on the same classpath as `mcp-core:2.2.1` + `mcp-json-jackson2:2.2.1` fails at Spring context startup with `NoClassDefFoundError: io/modelcontextprotocol/json/jackson/JacksonMcpJsonMapper` (SDK `0.18.x` used package `io.modelcontextprotocol.json.jackson`, whereas SDK `2.2.1` moved the Jackson 2 binding to `io.modelcontextprotocol.json.jackson2`). Therefore, Path B1 (removing `spring-ai-starter-mcp-server-*` while keeping `spring-ai-model` and bridging `@Tool`/`ToolCallback`) is the supported migration route.
2. **Sync streaming cancellation**: When an HTTP client disconnects mid-SSE stream, the server remains healthy for subsequent requests and bounded tasks exit cleanly, but the synchronous handler thread is not interrupted automatically by the SDK and logs `DefaultAsyncNotifier: Failed to emit notification ... FAIL_CANCELLED`. Any future Starter must add timeout/cancellation guards for sync streaming tools.
3. **HMAC signing != encryption**: Verified in `HostADay3VerificationTest` — `HmacRequestStateCodec` seals state with Base64URL-encoded plaintext payload + HMAC signature (tamper detection only; secrets must never be stored in `requestState`, and `open(...)` returns `null` on wrong key, tampering, principal/tenant mismatch, or TTL expiry).

## Docs & Governance

- [Architecture & Technical Choices](docs/ARCHITECTURE.md)
- [Roadmap](docs/ROADMAP.md)
- [Acceptance Criteria](docs/ACCEPTANCE_CRITERIA.md)
- [M0 Go / No-Go Evidence Summary](docs/M0_GO_NOGO_SUMMARY.md)
- [Review Tracker](docs/REVIEW_TRACKER.md)
