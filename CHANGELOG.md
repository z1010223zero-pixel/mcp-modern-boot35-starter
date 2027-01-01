# Changelog

All notable changes to `mcp-modern-boot35-starter` are documented in this file.

## [0.2.0] - 2027-01-01

### Added
- Optional Actuator health reporting for the `mcpModern` component, including transport readiness, tool count, HMAC mode and bounded streaming counters. Hosts with Actuator can opt out with `management.health.mcpModern.enabled=false`.
- Authenticated Actuator health in the order migration demo, with details hidden by default.
- Regression coverage for key rotation and expiry, observation cleanup, streaming interruption, concurrent security context isolation, method authorization and Micrometer metrics.
- [Migration guide](docs/MIGRATION_GUIDE.md) and [troubleshooting guide](docs/TROUBLESHOOTING.md) covering dependency conflicts, deployment, key rotation, shutdown and health diagnostics.

### Changed
- Updated the Central publishing plugin to `0.12.0` to handle deployment polling responses, refreshed CI actions and documented the published `0.1.0` artifacts.

### Fixed
- Sample transport and guard readiness after collecting health counters so concurrent probes observe shutdown during collection.
- Reject malformed media headers and trailing JSON values before dispatch with the default servlet transport and mapper. Added HTTP regressions for protocol mismatches, deep nesting and oversized chunked bodies.
- Corrected the rotation retirement window in the codec documentation and the verifier import when running the conformance tests as a module.

## [0.1.0] - 2026-12-30 (Release Candidate)

### Coordinates
- Maven Group ID: `io.github.z1010223zero-pixel`
- Artifact ID: `mcp-modern-boot35-starter`
- Version: `0.1.0`
- License: Apache License, Version 2.0

### Highlights
- **Stateless MCP `2026-07-28` ("Modern") auto-configuration for Spring Boot `3.5.16` / Java `17+`**:
  - Depends on `io.modelcontextprotocol.sdk:mcp-core:2.2.1` and `io.modelcontextprotocol.sdk:mcp-json-jackson2:2.2.1`.
  - Mounts `HttpServletMcpTransport` via `ServletRegistrationBean` (`asyncSupported=true`) with `SmartLifecycle` graceful shutdown coordination.
  - Preserves Spring Boot `3.5.16`'s core managed BOM without overrides (`tomcat-embed-core:10.1.55`, `spring-webmvc:6.2.19`, `reactor-core:3.7.19`, `jackson-databind:2.21.4`).
- **Security & Stateless MRTR**:
  - Fail-fast startup guards requiring a `>= 32`-byte `mcp.modern.server.state.hmac-secret` (unless dev-only `allow-ephemeral-key=true` is explicitly enabled).
  - **3-phase zero-downtime HMAC key rotation** via `RotatingRequestStateCodec` and `mcp.modern.server.state.verification-hmac-secrets` (Phase 1 pre-stage `NEW` while sealing with `OLD`; Phase 2 switch signing to `NEW` while verifying `OLD` bidirectionally; Phase 3 remove `OLD` after `ttl`).
  - Origin/Host validation via `DefaultServerTransportSecurityValidator` and execution-time `SecurityContext` container snapshotting (`McpModernSecurityContextSupport`).
  - `McpToolErrorMapper` SPI + `DefaultMcpToolErrorMapper` sanitizing internal exception details.
- **Tool Registration, Spring AI Bridge & Streaming**:
  - Explicit opt-in tool registration (`McpSyncTool` beans / `McpModernToolSource`) with fail-fast duplicate-name detection and deterministic `LinkedHashMap`-backed listing order.
  - Optional Spring AI `1.1.8` `@Tool` / `ToolCallbackProvider` bridge (`mcp.modern.server.spring-ai.bridge-enabled=true`).
  - Opt-in bounded `McpSyncStreamingGuard` (`max-concurrency`, `max-queue-capacity`, `default-timeout`, `shutdown-grace-period`) with overload rejection, queued-task timeout reclamation, shutdown cancellation, and cooperative interruption.
- **Observability & Tooling**:
  - Optional Micrometer `Observation` integration (`McpModernObservationAutoConfiguration`) with bounded low-cardinality tags, stackless sanitized `McpModernObservationException` categories, committed vs. uncommitted async status fidelity, and deterministic detached-filter cleanup.
  - Standard packaged `META-INF/spring-configuration-metadata.json` covering all 16 `mcp.modern.server.*` properties.
  - Packaging metadata (`LICENSE`, embedded `META-INF/LICENSE` in `.jar`/`-sources.jar`/`-javadoc.jar`, reproducible build timestamps, `scripts/verify_release_artifacts.py` manifest + conformance receipt cross-check) and opt-in manual `-Prelease` profile (`maven-gpg-plugin` + `central-publishing-maven-plugin`) plus `workflow_dispatch`-only `.github/workflows/release.yml`.

### Verified Conformance & Compatibility
- External official `@modelcontextprotocol/conformance@0.2.0` (`--spec-version 2026-07-28`): `24/24` tools-focused server scenarios (`11` core + `13` MRTR `input-required-result-*`), `80` passed checks, `0` failed, `0` warnings, `5` `SKIPPED` subscription checks, `1` `INFO` (`server-sse-multiple-streams` JSON response).
- Zero optional dependency leakage verified by standalone `mcp-modern-boot35-consumer-smoke`.
- Post-migration synthetic demo verified in `examples/order-service-migration-demo`.

### Scope & Security Boundaries
- Tools-focused Starter: `resources-*`, `prompts-*`, `completion-complete`, `caching`, `input-required-result-non-tool-request` (`prompts/get`), and optional `tasks-*` extensions are out of scope.
- Host applications own HTTP authentication (`SecurityFilterChain`), rate limiting, and business-level MRTR idempotency / replay deduplication.
- `HmacRequestStateCodec` / `RotatingRequestStateCodec` provide integrity and authenticity (tamper detection), **not** encryption; do not store secrets or sensitive PII in `requestState`.
- `McpSyncStreamingGuard` is an opt-in cooperative cancellation helper; non-interruptible running callbacks cannot be forcibly terminated by the JVM.
- Spring Boot `3.5.x` OSS support ended on `2026-06-30` (`3.5.16` is the final OSS release; commercial support continues through `2032-06-30`).
