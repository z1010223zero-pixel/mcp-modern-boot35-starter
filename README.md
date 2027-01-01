# mcp-modern-boot35-starter

[![Maven Central 0.2.0](https://img.shields.io/badge/Maven_Central-0.2.0-brightgreen)](https://central.sonatype.com/artifact/io.github.z1010223zero-pixel/mcp-modern-boot35-starter/0.2.0)
[![GitHub Release](https://img.shields.io/github/v/release/z1010223zero-pixel/mcp-modern-boot35-starter)](https://github.com/z1010223zero-pixel/mcp-modern-boot35-starter/releases)
[![CI](https://img.shields.io/github/actions/workflow/status/z1010223zero-pixel/mcp-modern-boot35-starter/m0-verify.yml?label=CI)](https://github.com/z1010223zero-pixel/mcp-modern-boot35-starter/actions/workflows/m0-verify.yml)
![Java 17+](https://img.shields.io/badge/Java-17%2B-blue)
![Spring Boot 3.5.x](https://img.shields.io/badge/Spring_Boot-3.5.x-6DB33F)
![MCP 2026-07-28](https://img.shields.io/badge/MCP-2026--07--28-5755aa)
[![Apache-2.0 License](https://img.shields.io/badge/License-Apache--2.0-blue)](LICENSE)

Expose Java methods as **stateless MCP tools at `POST /mcp`** in your Spring Boot 3.5 MVC service. Keep Boot’s managed dependencies and reuse your Spring AI tools, or start with a single Java bean.

| Spring AI 1.1.x | Spring AI 2.1+ (Boot 4) | mcp-modern-boot35-starter |
| --- | --- | --- |
| Boot 3.5 with legacy MCP | Boot 4 with native Modern MCP | Boot 3.5 with Modern MCP |
| No planned `2026-07-28` backport | Select `protocol: MODERN` | Use `McpSyncTool` or bridge Spring AI 1.1.8 `@Tool` methods |

## 60-second Quickstart

**1. Add the starter.** Version `0.2.0` is available on Maven Central. Add this dependency to your Java 17+ application.

```xml
<dependency>
    <groupId>io.github.z1010223zero-pixel</groupId>
    <artifactId>mcp-modern-boot35-starter</artifactId>
    <version>0.2.0</version>
</dependency>
```

**2. Bind to loopback.** In `application.yml`, allow a temporary signing key for local development.

```yaml
server:
  address: 127.0.0.1
mcp:
  modern:
    server:
      state:
        allow-ephemeral-key: true
```

**3. Register a tool.** Add these imports and put the bean method in a Spring configuration class.

```java
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import org.springframework.context.annotation.Bean;

@Bean
McpSyncTool hello(McpJsonMapper mapper) {
    var tool = McpSchema.Tool.builder("hello", mapper, """
        {"type":"object","properties":{}}
        """).description("Say hello").build();
    return McpSyncTool.of(tool, (ctx, req) -> McpSyncResponse.result(
        McpSchema.CallToolResult.builder()
            .addContent(McpSchema.TextContent.builder("Hello!").build())
            .isError(false).build()));
}
```

Start the app and point a `2026-07-28` client at `http://127.0.0.1:8080/mcp`. Run `tools/list`, then call `hello` with `{}`. Expect `Hello!`. See the [order service demo](examples/order-service-migration-demo/README.md) for authenticated curl requests and SSE progress.

**4. Check health (optional).** Add `spring-boot-starter-actuator` to the host. With details visible, the `components.mcpModern` section of `GET /actuator/health` looks like this for one idle tool.

```json
{
  "status": "UP",
  "details": {
    "protocol": "2026-07-28",
    "toolCount": 1,
    "hmacMode": "EPHEMERAL_DEV",
    "streamingGuard": { "maxConcurrency": 16, "active": 0, "queued": 0 }
  }
}
```

## Already using Spring AI?

Keep `spring-ai-model:1.1.8`, remove `spring-ai-starter-mcp-server-*` and set `mcp.modern.server.spring-ai.bridge-enabled=true`. The legacy server starter can fail at startup with `NoClassDefFoundError: JacksonMcpJsonMapper`. Reuse your existing `ToolCallbackProvider` or register the service containing your `@Tool` methods.

```java
@Bean
ToolCallbackProvider orderTools(OrderService orders) {
    return MethodToolCallbackProvider.builder().toolObjects(orders).build();
}
```

## Before deploying

Run the [production checklist](docs/PRODUCTION_CHECKLIST.md) on a staging replica before shifting traffic.

- Your host owns HTTP authentication and authorization. Configure trusted hosts and origins alongside your listener and `SecurityFilterChain`.
- Disable ephemeral keys and supply a shared random `mcp.modern.server.state.hmac-secret` of at least 32 UTF-8 bytes across nodes. **HMAC provides integrity, not encryption.** Keep secrets out of `requestState`.
- Use `McpSyncStreamingGuard` for bounded work. Cancellation is cooperative. An SSE disconnect alone leaves the callback running.
- This starter focuses on tools. The [official runner fixture](conformance/mcp-modern-boot35-conformance-fixture/README.md) documents the tested scenarios, skipped subscriptions and excluded non-tool features.

<details>
<summary>Actuator visibility, shutdown and custom codecs</summary>

Add `org.springframework.boot:spring-boot-starter-actuator` to the host application to
enable `McpModernHealthAutoConfiguration` and its `mcpModernHealthIndicator` bean.
Look for `mcpModern` in `/actuator/health`. Set `management.health.mcpModern.enabled=false`
to disable just this indicator. Actuator's normal component and detail visibility settings apply.

The indicator reports `UP` while the transport is running and `OUT_OF_SERVICE` when it
stops or the streaming guard shuts down. During graceful shutdown Tomcat drains before
the transport stops, so the final status may no longer be reachable over HTTP.
Details include `protocol`, registered `toolCount`, `hmacMode` (`SINGLE_KEY`, `ROTATING`,
or `EPHEMERAL_DEV`), and nested `streamingGuard` counters (`maxConcurrency`, `active`, `queued`) when present.
Custom repositories or codecs can leave the count or mode unavailable, in which case
the field is omitted. No keys, hashes, or tool names are returned.

</details>

<details>
<summary>Migration incompatibility, SSE cancellation and HMAC test evidence</summary>

Known caveats & verified incompatibilities:
1. **Path B2 incompatibility (Legacy Spring AI 1.1 MCP starter coexistence)**: Keeping `spring-ai-starter-mcp-server-webmvc:1.1.8` on the same classpath as `mcp-core:2.2.1` + `mcp-json-jackson2:2.2.1` fails at Spring context startup with `NoClassDefFoundError: io/modelcontextprotocol/json/jackson/JacksonMcpJsonMapper` (SDK `0.18.x` used package `io.modelcontextprotocol.json.jackson`, whereas SDK `2.2.1` moved the Jackson 2 binding to `io.modelcontextprotocol.json.jackson2`). Therefore, Path B1 (removing `spring-ai-starter-mcp-server-*` while keeping `spring-ai-model` and bridging `@Tool`/`ToolCallback`) is the supported migration route.
2. **Sync streaming cancellation**: When an HTTP client disconnects mid-SSE stream, the server remains healthy for subsequent requests and bounded tasks exit cleanly, but the synchronous handler thread is not interrupted automatically by the SDK and logs `DefaultAsyncNotifier: Failed to emit notification ... FAIL_CANCELLED`. Use `McpSyncStreamingGuard` for bounded work and cooperative timeout cancellation. A disconnect alone does not cancel the callback.
3. **HMAC signing != encryption**: Verified in `HostADay3VerificationTest` — `HmacRequestStateCodec` seals state with Base64URL-encoded plaintext payload + HMAC signature (tamper detection only; secrets must never be stored in `requestState`, and `open(...)` returns `null` on wrong key, tampering, principal/tenant mismatch, or TTL expiry).

</details>

## Docs & Governance

- [Local Tomcat loopback benchmarks and SSE backpressure checks](docs/BENCHMARKS.md)
- [Enterprise migration guide for Spring AI 1.1.x and raw MCP SDK applications](docs/MIGRATION_GUIDE.md)
- [Troubleshooting migration, HMAC rotation, SSE shutdown and Central publishing](docs/TROUBLESHOOTING.md)
- [Architecture & Technical Choices](docs/ARCHITECTURE.md)
- [Roadmap](docs/ROADMAP.md)
- [Acceptance Criteria](docs/ACCEPTANCE_CRITERIA.md)
- [M0 Go / No-Go Evidence Summary](docs/M0_GO_NOGO_SUMMARY.md)
- [Review Tracker](docs/REVIEW_TRACKER.md)
- [Release Readiness Checklist](docs/RELEASE_CHECKLIST.md)
- [Changelog](CHANGELOG.md)
- [License (Apache-2.0)](LICENSE)

## Reproducible Verification

The [0.2.0 starter JAR on repo1.maven.org](https://repo1.maven.org/maven2/io/github/z1010223zero-pixel/mcp-modern-boot35-starter/0.2.0/mcp-modern-boot35-starter-0.2.0.jar) returned HTTP 200 with 58453 bytes and SHA-256 `cfbf7f3fef25ef68bc11029e40bb3ede4b51608c3135bd755f89c13b66b848cb`.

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
# M2 external official MCP 2026-07-28 Conformance Runner (@modelcontextprotocol/conformance@0.2.0, requires Node 22+)
cd ../.. && bash conformance/run-official-conformance.sh
```

GitHub Actions CI (`.github/workflows/m0-verify.yml`) runs all M0 and M1 checks (including the standalone packaged-JAR consumer smoke test) plus Spring Boot `3.5.16` BOM integrity assertions on every push to `main`.

## Project history and verification evidence

<details>
<summary>Why Boot 3.5 and how the M0, M1 and M2 milestones were verified</summary>

## Problem Statement

- Official Spring AI `2.1+` supports the stateless **MCP `2026-07-28`** specification (`protocol: MODERN`), but requires **Spring Boot 4.x**.
- In `spring-projects/spring-ai#6954`, Spring maintainers confirmed they do not plan to backport MCP `2026-07-28` support to Spring Boot `3.5.x` / Spring AI `1.1.x`.
- While Spring Boot `3.5.x` OSS support ended on `2026-06-30` (`3.5.16` is the final OSS release), commercial support runs through `2032-06-30` and many production enterprise codebases cannot upgrade to Spring Boot 4.x / Spring Framework 7 / Jackson 3 immediately.

This project provides a migration-friendly path so existing Spring Boot `3.5.x` / Java `17+` services can adopt stateless MCP `2026-07-28` without forcing a host framework upgrade.

### Milestones through 0.1.0

| Milestone | Scope | Status |
| :--- | :--- | :--- |
| **M0 Day 1 (`poc/host-a-vanilla`)** | Vanilla Spring Boot `3.5.16` + Java 17 + `mcp-core:2.2.1` + `mcp-json-jackson2:2.2.1` (no Boot BOM overrides); `DOT-001`/`DOT-002`/`DOT-003` verified by Dot + official `McpClient.sync` interop + 2-node HTTP MRTR continuation | **Implemented & verified in isolated sandbox (14/14 Host A tests passed; 13/13 verified in CI `52282819991`)** |
| **M0 Day 2 (`poc/host-b-spring-ai-11`)** | Spring Boot `3.5.16` + Spring AI `1.1.8` (`@Tool`/`ToolCallback`, `@Transactional`, `@PreAuthorize`) Path B1 bridge + `DOT-004`/`DOT-005`/Issue `#1` verified by Dot + complex `@ToolParam` schema parity + full-context duplicate provider startup test + reproducible Path B2 profile | **Path B1 verified (9/9 tests passed); Path B2 conflict reproducible via `-Plegacy-mcp-coexistence`** |
| **M0 Day 3 (`HostADay3VerificationTest`)** | Explicit shared-key `HmacRequestStateCodec` security boundaries + real Tomcat `10.1.55` graceful & forced-timeout shutdown under active in-flight SSE (`DOT-006` verified by Dot) | **Implemented & verified in isolated sandbox (5/5 tests passed)** |
| **M1 (Starter — `starter/mcp-modern-boot35-starter` & `starter/mcp-modern-boot35-consumer-smoke`)** | `io.github.z1010223zero-pixel:mcp-modern-boot35-starter:0.1.0` (Apache-2.0): `mcp.modern.server.*` auto-configuration + Spring Boot configuration metadata (`META-INF/spring-configuration-metadata.json`, 16 properties), fail-fast HMAC/duplicate-tool startup guards, 3-phase zero-downtime HMAC key rotation (`RotatingRequestStateCodec`, `mcp.modern.server.state.verification-hmac-secrets`), deterministic tool listing order, opt-in bounded `McpSyncStreamingGuard` (overload rejection, queued timeout reclamation & shutdown cancellation, single-sample `SecurityContext` snapshot & cleanup), `McpToolErrorMapper` SPI, opt-in Spring AI `1.1.8` `@Tool` bridge, optional Micrometer `Observation` integration (`McpModernObservationAutoConfiguration`, sanitized low-cardinality tags & error categories, async SSE & disconnect lifecycle), standalone consumer JAR smoke test without optional deps, `META-INF/LICENSE` in all 3 JARs (`.jar`/`-sources.jar`/`-javadoc.jar`), reproducible timestamps, opt-in `-Prelease` GPG/Central profile, and Starter-level multi-node MRTR + real container graceful shutdown tests | **Completed — `DOT-008`..`DOT-016`, `DOT-021`, `DOT-022` & Issues `#2`/`#3` all `VERIFIED`/`CLOSED` (`origin/dot-audit@3624f39`, CI `52635022537`, `41/41` Starter, `5/5` consumer smoke, `BOM_VERIFY_OK`)** |
| **M2 (Conformance & Release)** | Starter-level internal MCP `2026-07-28` protocol integration & official `McpClient.sync` interop suite (`McpModernProtocolConformanceRealHttpTest` `4/4`, `DOT-017` `VERIFIED`), post-migration synthetic Spring Boot 3.5 demo (`examples/order-service-migration-demo` `5/5`, `BOM_VERIFY_OK`, `DOT-018` `VERIFIED`), official external `@modelcontextprotocol/conformance@0.2.0` harness (`conformance/run-official-conformance.sh` + `verify_conformance_results.py`, `24/24` core + MRTR `input-required-result-*` scenarios: `80` passed / `0` failed / `0` warnings / `5` skipped / `1` info, CI `52635022537` `success` + artifact `18193970093`), `scripts/verify_release_artifacts.py`, `LICENSE` (Apache-2.0), `CHANGELOG.md`, manual `.github/workflows/release.yml`, & single-build release runbook (`docs/RELEASE_CHECKLIST.md`) | **`0.1.0` published on Maven Central — `DOT-001`..`DOT-022` & `#1`..`#3` all `VERIFIED`/`CLOSED` (`origin/dot-audit@3624f39`)** |

</details>

<details>
<summary>Published 0.1.0 artifacts and SHA-256</summary>

`io.github.z1010223zero-pixel:mcp-modern-boot35-starter:0.1.0` is published on [Maven Central](https://central.sonatype.com/artifact/io.github.z1010223zero-pixel/mcp-modern-boot35-starter/0.1.0). See the [GitHub release](https://github.com/z1010223zero-pixel/mcp-modern-boot35-starter/releases/tag/v0.1.0) for release notes and downloads.

The SHA-256 of [`mcp-modern-boot35-starter-0.1.0.jar`](https://repo1.maven.org/maven2/io/github/z1010223zero-pixel/mcp-modern-boot35-starter/0.1.0/mcp-modern-boot35-starter-0.1.0.jar) is `fc8db6b5df62ba2d572eca94485178fa096077d43b692b1cbcb30bea3a8717c0`.

</details>

<details>
<summary>Resolved versions and dependency trees</summary>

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

</details>

<details>
<summary>Historical 0.1.0 sandbox results and conformance receipt</summary>

Historical 0.1.0 sandbox results (before the [0.2.0 changes](CHANGELOG.md#020---2027-01-01)):
- `poc/host-a-vanilla`: `Tests run: 14, Failures: 0, Errors: 0, Skipped: 0` (`HostARealHttpIntegrationTest`: 7/7; `HostADay3VerificationTest`: 5/5 covering shared-key `HmacRequestStateCodec` boundaries, positive pre-shutdown probe + strict `503`/`ConnectException` drain-barrier Tomcat `10.1.55` graceful shutdown under an active SSE stream, stalled-stream `TimeoutException` negative self-check, slow-accepting-server `TIMED_OUT_INCONCLUSIVE` negative self-check, and forced shutdown timeout abort when an active SSE stream exceeds `timeout-per-shutdown-phase`; `HostAModernClientInteropTest`: 1/1 end-to-end interoperability using the official `McpClient.sync` + `HttpClientMcpTransport` client; `HostAMultiNodeMrtrHttpTest`: 1/1 real two-node embedded Tomcat HTTP MRTR continuation with cross-principal hijack and tamper rejection).
- `poc/host-b-spring-ai-11` (Path B1): `Tests run: 9, Failures: 0, Errors: 0, Skipped: 0` (`HostBRealHttpIntegrationTest`: 6/6 verifying full `JsonNode` tree schema equality against the original Spring AI `1.1.8` `ToolCallback` baseline + negative top-level `additionalProperties` mutation test, fail-fast startup rejection on duplicate tool names across multiple `ToolCallbackProvider`s, `@PreAuthorize` negative & positive enforcement, and `@Transactional` commit & rollback with sanitized public error contract; `HostBErrorContractHttpTest`: 1/1 verifying direct & 3-layer wrapped auth/business/internal exception mapping over real HTTP with decoupled literal expectations and full-envelope marker checks; `HostBComplexSchemaHttpTest`: 1/1 verifying nested `record`, `enum`, `List<String>`, and optional `@ToolParam(required = false)` full `JsonNode` tree parity + real HTTP `tools/call`; `HostBDuplicateProviderStartupTest`: 1/1 verifying full Spring Boot context startup failure when two `@Bean ToolCallbackProvider`s declare a colliding tool name).
- `poc/host-b-spring-ai-11` (Path B2 `-Plegacy-mcp-coexistence`): Fails Spring context startup as expected with `NoClassDefFoundError: io/modelcontextprotocol/json/jackson/JacksonMcpJsonMapper`.
- `starter/mcp-modern-boot35-starter` (`0.1.0` RC: M1 complete + 3-phase HMAC rotation + M2 internal protocol & hardened concurrent multi-SSE suite + `-sources.jar` + `-javadoc.jar`): `Tests run: 41, Failures: 0, Errors: 0, Skipped: 0` (`McpModernStarterRealHttpTest`: 2/2; `McpModernConcurrentMultiSseRealHttpTest`: 2/2 verifying 3 simultaneous guarded real HTTP SSE streams with per-stream independent gate release to natural EOF, exact 3-frame cardinality, async worker `SecurityContextHolder` propagation & `progressToken` isolation, zero cross-stream leakage, confirmed dual `step-1` barrier before sibling disconnect, and `McpSyncStreamingGuard` active-slot reclamation; `McpModernSpringAiBridgeRealHttpTest`: 2/2 with strict no-error/integral-`id`/real-array checks on opt-out + schema/security/tx/error parity on opt-in; `McpModernStarterSecurityAndStartupTest`: 7/7 including fail-fast guards for blank/short `verification-hmac-secrets` and ephemeral-key rotation conflicts; `McpModernStarterConditionMatrixTest`: 3/3 verifying global disabled + bridge enabled clean Servlet boot & HTTP `404`, non-Servlet + bridge enabled clean boot, and default opt-out; `McpSyncStreamingGuardReliabilityRealHttpTest`: 6/6 verifying bounded zero-queue pool `STREAM_OVERLOADED` rejection & slot reclamation, cooperative cancel vs. uncooperative delayed exit distinction, async worker `@PreAuthorize` propagation, single-sample `SecurityContext` isolation (`DOT-015`) & `SecurityContextHolder` cleanup, and `destroy()` termination; `McpSyncStreamingGuardQueuedLifecycleRealHttpTest`: 2/2 verifying positive-capacity queue timeout slot reclamation + non-execution over real HTTP and `destroy()` explicit `STREAM_SHUTTING_DOWN` cancellation of drained queued tasks before business deadline; `McpModernStarterMultiNodeAndShutdownRealHttpTest`: 5/5 verifying two independent Starter-bootstrapped Tomcat nodes performing cross-node stateless MRTR continuation with exact HTTP `400` / `-32602` hijack & tamper rejection + zero resume-callback side effects (`DOT-011`), 4-node 3-phase zero-downtime HMAC key rotation (`verification-hmac-secrets`) with bidirectional mixed-cluster continuation (`Phase1 <-> Phase2`), skip-Phase-1 negative rejection, Phase 3 retirement, and short-TTL (`1s`) expiry enforcement, negative contract self-check, and real Spring Boot container graceful shutdown completing an active in-flight SSE stream after the Tomcat `503`/`ConnectException` drain barrier; `McpModernObservationRealHttpTest`: 8/8 verifying bounded low-cardinality Micrometer `Observation` tags, sanitized `McpModernObservationException` categories with zero PII/secret leakage (`DOT-012`), committed vs. uncommitted async timeout/error status fidelity & unstarted-stream `cancelled` cleanup (`DOT-013`), real `/mcp` pre-tool rejection + mid-stream SSE disconnect + subsequent request isolation, host-replaced filter deterministic detached cleanup (`DOT-016`), host-replaced `McpSyncToolRepository` compatibility, and disabled/absent-registry condition matrix; `McpModernProtocolConformanceRealHttpTest`: 4/4 verifying official `McpClient.sync` + `HttpClientMcpTransport` end-to-end interoperability (`server/discover`, `tools/list`, JSON `tools/call`, gate-latched real-time SSE progress, business `isError=true`, unlisted tool `McpException`), real HTTP transport security (host `SecurityFilterChain` `401`, `403` untrusted `Origin`, `421` untrusted `Host` via raw TCP `Socket`, `405` `GET`/`DELETE`, same-request `Content-Type: application/json` (`200`) vs `text/plain` (`415`)), strict zero-coercion JSON-RPC 2.0 error envelopes with independent numeric literals (`-32700`, `-32020`, `-32601` with HTTP `404`, `-32602`, `-32022`, and boolean `isError=true`), and 6 negative verifier controls (`DOT-017` `VERIFIED`)) + `BOM_VERIFY_OK`. Note: host applications own HTTP authentication (`SecurityFilterChain`), `McpSyncStreamingGuard` is an opt-in bounded helper with cooperative interruption (not automatic global timeout for unguarded tools), `McpModernProtocolConformanceRealHttpTest` is an internal protocol integration suite (not a substitute for the external official MCP Conformance Runner), and in Spring Boot `3.5.16` `micrometer-observation` is a mandatory compile-scope transitive of `spring-web:6.2.19` while the `ObservationRegistry` bean remains optional (dormant unless Actuator or a user bean registers one).
- `starter/mcp-modern-boot35-consumer-smoke` (standalone packaged JAR consumer): `Tests run: 5, Failures: 0, Errors: 0, Skipped: 0` (`ConsumerMinimalClasspathRealHttpTest`: confirms `SecurityContextHolder` and `ToolCallbackProvider` are absent from the consumer classpath, confirms `ObservationRegistry` and observation beans stay dormant without Actuator/user registry, opens the exact installed starter JAR via `CodeSource` to verify packaged `META-INF/spring-configuration-metadata.json` strictly matches all 16 `mcp.modern.server.*` types/defaults without JSON coercion + 4 negative verifier controls including 64-bit integer overflow `1L << 32`, verifies real HTTP `server/discover`, `tools/list`, `tools/call` with `principal=anonymous`, `McpSyncStreamingGuard` timeout & `DefaultMcpToolErrorMapper` sanitization without Spring Security, and `enabled=false` → HTTP `404`; resolved tree confirms exact Boot `3.5.16` `tomcat-embed-core:10.1.55`, `spring-webmvc:6.2.19`, `reactor-core:3.7.19`, `jackson-databind:2.21.4` with zero `spring-security`/`spring-ai` leakage).
- `examples/order-service-migration-demo` (M2 post-migration synthetic Spring Boot 3.5.16 demo): `Tests run: 5, Failures: 0, Errors: 0, Skipped: 0` (`OrderServiceMigrationDemoRealHttpTest`: verifies loopback-only `server.address: 127.0.0.1` configuration + live Tomcat `Connector` bind address, blank default `hmacSecret` with ephemeral key enabled only on loopback, and `OrderDemoStartupGuard` fail-fast `IllegalStateException` on non-loopback `0.0.0.0` startup (`DOT-018` `VERIFIED`), existing `/api/orders/{id}` REST API coexistence and host `SecurityFilterChain` `401` enforcement, official `McpClient.sync` `server/discover`/`tools/list`/bridged Spring AI `1.1.8` `@Tool` read & `@Transactional` JDBC write commit visible over REST + business-validation rollback verified in H2 + `@PreAuthorize("hasRole('ORDER_WRITE')")` `ACCESS_DENIED` with zero DB side effects, native Modern guarded async tool `audit_order_summary` via `McpSyncStreamingGuard` with `SecurityContext` propagation + native SSE progress streaming tool `stream_order_export`, and Micrometer `Observation` recording with zero argument/password leakage) + `BOM_VERIFY_OK`.
- `conformance/mcp-modern-boot35-conformance-fixture` (M2 external official `@modelcontextprotocol/conformance@0.2.0` runner): `OFFICIAL_CONFORMANCE_SUMMARY: PASS=24 FAIL=0 TOTAL=24 VERIFY_RC=0` (`RECEIPT_VERIFY_OK: scenarios=24/24 passed=80 failed=0 warnings=0 skipped=5 info=1`, `CONFORMANCE_FIXTURE_BOM_OK`, `test_conformance_harness.py` `5/5 OK`) across 11 core scenarios (`server-stateless` `25` passed + `5` `SKIPPED` subscription checks, `tools-list` `4/4`, `tools-call-simple-text`, `tools-call-image`, `tools-call-audio`, `tools-call-embedded-resource`, `tools-call-mixed-content`, `tools-call-error`, `tools-call-with-progress`, `server-sse-multiple-streams` `1` passed + `1` `INFO` JSON response, `dns-rebinding-protection`) plus 13 MRTR `input-required-result-*` scenarios (`basic-elicitation`, `basic-sampling`, `basic-list-roots`, `request-state`, `multiple-input-requests`, `multi-round`, `missing-input-response`, `result-type`, `unsupported-methods`, `tampered-state`, `capability-check`, `ignore-extra-params`, `validate-input`; `34/34` passed, `0` skipped, `0` info) on loopback-only `127.0.0.1` (`LoopbackOnlyGuard`) with exclusive per-run output directory, identity-bound readiness, strict raw `checks.json` + Starter JAR SHA-256 receipt verification, and CI artifact upload. Non-tool features (`resources-*`/`prompts-*`/`completion`/`caching`/`input-required-result-non-tool-request`/`tasks-*`) are out-of-scope for this tools-focused Starter.

</details>
