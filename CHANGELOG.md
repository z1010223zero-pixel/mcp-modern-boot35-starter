# Changelog

All notable changes to `mcp-modern-boot35-starter` are documented in this file.

## [Unreleased]

### Fixed
- Report MCP health as `OUT_OF_SERVICE` when context shutdown begins while Tomcat drains accepted streams and queued calls. Reject work caught between dequeue and forced shutdown, return a sanitized shutdown error for interrupted callbacks, and close the server even if transport cleanup fails.
- Fall back to a generic business error for any ISO control character in an allowlisted message. Cover concurrent Spring AI and native tool calls, ordered wrappers, malformed JSON and observation outcomes over HTTP.
- Avoid duplicate request observations on re-entry and async or error redispatch. Finish observations when async restart races completion and keep the first failure category and outcome consistent.
- Isolate calls without a transport context from ambient Spring Security credentials and restore the caller afterward.
- Reject noncanonical Base64URL signatures on request state for both primary and verification keys. Add concurrent rotation, clock boundary and payload tests, plus health checks during streaming saturation, recovery and shutdown.
- Fall back to a generic business error when an allowlisted tool exception contains CR or LF. Cover ordered tool wrappers, contributed tools and sanitized observation failures.
- Reject malformed dependency rows and conflicting Spring Boot or MCP SDK versions. Accept UTF-8 BOM and CRLF in dependency trees and conformance receipts.
- Reject snapshot and duplicate release artifacts, duplicate JAR entries and signed bundles missing the staged POM. Validate complete SHA-256 sidecar sets when supplied or requested with `--require-checksums`.
- Reject duplicate JSON keys and non-standard numeric constants in conformance checks and runner exit codes. Whitespace-only check IDs now fail verification.
- Reject control characters and identifiers longer than 64 UTF-16 code units in demo order IDs, customer codes and export batch IDs before database access or progress reporting.
- Match Host and Origin case-insensitively, normalize allowlist entries and reject wildcard hosts at startup. A concrete host may still use a wildcard port. Normalize endpoint slashes and reject blank paths.
- Reject malformed UTF-8 before tool dispatch, including in chunked requests (HTTP `400`). Invalid or non-UTF-8 JSON charsets return `415`. Non-POST requests reaching the MCP servlet filter return `405` with `Allow: POST`. See [HTTP diagnostics](docs/TROUBLESHOOTING.md#http-errors-at-mcp).
- Apply `TimeBoundHmacCodec` to primary and rotation keys. Reject future-dated state (`exp > now + ttl`), missing or invalid integer expiry, padded Base64URL and trailing JSON. Preserve health reporting for wrapped HMAC codecs.
- Restore the caller's `SecurityContext` and clear streaming workers' contexts even when reading the authentication snapshot throws.
- Re-register the observation listener in `onStartAsync` so the final `onComplete` cleans up unfinished streams and stops the request observation exactly once.
- Keep the transport's `SmartLifecycle` stopped after graceful close. Calling `start()` again cannot restore readiness without a new application context.
- Use nanosecond waits in `McpSyncStreamingGuard` to preserve sub-millisecond deadlines and saturate very large durations without overflow. Reject negative shutdown grace periods.
- Reject blank export `batchId` values during input validation in the order demo.
- Guard `McpModernObservationFilter` against `IllegalStateException` when async completes before listener registration, fail fast on `null` work in `McpSyncStreamingGuard`, and sanitize `null` streaming tool outcomes.
- Guard `validateMediaHeaders` against `null` `Content-Type` (`415`) and `null`/empty `Accept` header lists instead of throwing `NullPointerException`.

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
